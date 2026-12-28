# images-reader

Bedrock 的 OpenAI 兼容接口需要内联图片，不能直接使用 http(s) 图片地址。这个 SDK 在请求发出前，把 OpenAI 请求体里的 http(s) 图片换成 base64 data URI。图片由一个隔离的 Lambda 下载、校验并重新编码，应用进程本身不访问用户给的地址。

```
应用 (langchain4j / Spring / 任意 HTTP 客户端)
  └─ images-reader SDK ── 找出 image_url ──► Lambda (非 VPC，只能 IAM 调用) ──► 公网图片
       └─ 换成 data URI 后的请求 ──► Bedrock，或前面的 OpenAI 兼容网关
```

| 目录 | 内容 |
|---|---|
| `images-reader-sdk` | 核心，JDK 17+。输入 OpenAI JSON，输出 OpenAI JSON |
| `images-reader-langchain4j` | langchain4j 适配，已验证 1.0.0 和 1.25.0 |
| `images-reader-spring-boot-starter` | 自动配置，已验证 Spring Boot 3.5 和 4.2 |
| `lambda` | 下载和图片处理，Python 3.13 |
| `integration-tests` | 端到端测试 |

## 1. 部署 Lambda

需要 Python 3.11+ 和 AWS CLI。

```sh
lambda/build.sh
cd lambda
aws cloudformation package --template-file template.yaml --s3-bucket <你的部署桶> --output-template-file packaged.yaml
aws cloudformation deploy --template-file packaged.yaml --stack-name images-reader --capabilities CAPABILITY_IAM \
  --parameter-overrides AllowedDomains="" MaxRedirects=0
```

把输出里的 `InvokePolicyArn` 挂到应用的 IAM 角色上。应用在没有公网出口的子网里时，还需要 Lambda 的 VPC endpoint。

默认预留 50 并发（`ReservedConcurrency`）。新账号的并发配额可能不够，部署报错时调低它或先提升配额。

## 2. 接入

构件发布在 GitHub Packages。它的 Maven 仓库即使对公开包也要求登录，所以先在 `~/.m2/settings.xml` 里配一个有 `read:packages` 权限的 token：

```xml
<servers>
  <server><id>images-reader</id><username>GitHub 用户名</username><password>${env.GITHUB_TOKEN}</password></server>
</servers>
```

然后在项目的 `pom.xml` 里加仓库和依赖。`artifactId` 按下面的接入方式选：

```xml
<repositories>
  <repository><id>images-reader</id><url>https://maven.pkg.github.com/claw-works/images-reader</url></repository>
</repositories>

<dependency>
  <groupId>io.github.cloudbeer</groupId>
  <artifactId>images-reader-spring-boot-starter</artifactId>
  <version>0.1.0</version>
</dependency>
```

不想配 token 的话，克隆本仓库后执行 `mvn install`，版本号用 `0.1.0-SNAPSHOT`。

**Spring Boot + langchain4j**：加依赖 `images-reader-spring-boot-starter` 和配置，不用改代码。

```yaml
images-reader:
  function-name: images-reader
  region: us-west-2
  allowed-domains: ["cdn.example.com", "*.example.org"]   # 不写则允许所有公网域名
```

**只用 langchain4j**：依赖 `images-reader-langchain4j`。同步、流式、异步都支持。

```java
ImagesReader reader = ImagesReader.create(ImagesReaderConfig.builder()
        .functionName("images-reader").region("us-west-2").build());   // 整个应用共用一个

OpenAiChatModel.builder()
        .baseUrl(baseUrl).apiKey(key).modelName(model)
        .httpClientBuilder(new ImagesReaderHttpClientBuilder(reader))
        .build();
```

**Spring RestClient / RestTemplate**：把 starter 提供的 `ImagesReaderClientHttpRequestInterceptor` 加到调用模型的客户端上。

**其他任何客户端**：依赖 `images-reader-sdk`，自己处理请求体。

```java
String body = reader.inlineImages(openAiRequestJson);   // 或 inlineImagesAsync
```

支持 Chat Completions 的 `image_url` 和 Responses 的 `input_image`。已经是 `data:` 的图片原样保留。`s3://` 会被拒绝：地址由终端用户填写，放行等于让他们用你的权限读 S3。

## 3. SDK 配置

Spring 用下面的键；非 Spring 应用可以用同名键加 `ImagesReaderConfig.fromProperties(...)`，或用 builder。

| `images-reader.` | 默认值 | 说明 |
|---|---|---|
| `function-name` | 必填 | 函数名或 ARN |
| `region` | AWS SDK 默认 | |
| `endpoint-override` | | Lambda VPC endpoint 或本地测试 |
| `allowed-domains` | 空，不限制 | `a.com` 只匹配自身，`*.a.com` 只匹配子域名 |
| `on-failure` | `fail` | `replace-with-text`：失败的图换成 `[image unavailable: CODE]`，请求继续 |
| `timeout-seconds` | 30 | 一个请求里所有图片的总时限 |
| `max-images-per-request` | 20 | |
| `max-concurrency` | 32 | 本应用实例并行调用 Lambda 的上限。实例数 × 此值不要超过 `ReservedConcurrency`，否则高峰时会被限流，报 `LAMBDA_ERROR` |
| `max-payload-bytes` | 30000000 | 换成 base64 之后的请求体上限，应低于模型接口和网关的限制 |
| `max-url-length` | 4096 | |
| `cache-max-bytes` / `cache-ttl-seconds` | 64000000 / 600 | 多轮对话会重发历史图片，缓存避免重复下载 |
| `failure-cache-ttl-seconds` | 30 | 失败地址在此期间不重试 |
| `langchain4j.enabled` | true | 仅 starter：是否自动包装 langchain4j 的 HTTP 客户端 |

多轮对话建议用 `replace-with-text`。否则历史里一个过期的预签名链接会让之后每一轮都失败。

## 4. Lambda 环境变量

`template.yaml` 提供了前三个的参数。

| 变量 | 默认值 | |
|---|---|---|
| `ALLOWED_DOMAINS` | 空 | 全局白名单，SDK 只能在此基础上收窄 |
| `MAX_REDIRECTS` | 0 | 最多 3，每一跳都重新校验，且不允许 https 跳到 http |
| `MAX_DIMENSION` | 2048 | 输出长边。图片越大，消耗的 token 越多 |
| `ALLOWED_FORMATS` | JPEG,PNG,GIF,WEBP,BMP,TIFF,ICO,AVIF,HEIF,JPEG2000 | |
| `ALLOWED_PORTS` | 80,443 | |
| `MAX_DOWNLOAD_BYTES` | 20000000 | |
| `MAX_PIXELS` | 50000000 | 解码前按文件头检查 |
| `MAX_OUTPUT_BYTES` | 3500000 | Lambda 同步响应上限 6 MB |
| `FETCH_TIMEOUT_SECONDS` | 10 | 绝对时限，含 DNS，慢速滴流也会被切断 |
| `DECODE_TIMEOUT_SECONDS` | 10 | 与上一项之和要小于函数超时（25 秒） |
| `DECODE_MEMORY_MB` | 1600 | 要小于函数内存（2048 MB） |
| `MAX_URL_LENGTH` | 4096 | |

## 5. 错误码

`ImagesReaderException.code()`。langchain4j 里不可重试的错误包装成 `InvalidRequestException`，原异常在 `getCause()`。

| 类别 | 错误码 |
|---|---|
| 地址不允许 | `INVALID_URL` `UNSUPPORTED_SCHEME` `DOMAIN_NOT_ALLOWED` `ADDRESS_BLOCKED` `REDIRECT_BLOCKED` |
| 下载失败 | `DNS_FAILED` `HTTP_STATUS` `FETCH_FAILED` `TOO_LARGE` `TIMEOUT` |
| 不是可用的图片 | `UNSUPPORTED_FORMAT` `TOO_MANY_PIXELS` `DECODE_FAILED` |
| 整个请求 | `INVALID_PAYLOAD` `TOO_MANY_IMAGES` `PAYLOAD_TOO_LARGE` |
| Lambda 自身 | `FUNCTION_FAILED`（函数崩溃或超时）`LAMBDA_ERROR`（调用失败，可重试） |
| 应用过载 | `OVERLOADED`（等待的图片太多，可重试） |

## 6. 安全设计

- **SSRF**：域名只解析一次，所有结果都必须是公网地址，然后直接连接这个已校验的 IP，DNS rebinding 无效。回环、内网、链路本地、CGNAT、IPv6 ULA、NAT64、6to4 都会拦截。
- **隔离**：Lambda 不进 VPC，没有公网 URL，执行角色只能写自己的日志。
- **解码**：每张图在一次性子进程里解码，限制 CPU 时间和内存，进程里没有 AWS 凭证。恶意图片只会让自己失败。
- **图片**：按文件内容识别格式，不看 `Content-Type`。原始字节不会转发，输出一律是重新编码的 PNG 或 JPEG，不带 EXIF。
- **日志**：Lambda 日志和异常信息只含域名，不含路径和参数，因为预签名 URL 的签名在参数里。

应用自己要做的：

- **按用户限流**。SDK 有总并发和排队上限，但不区分用户。一个用户大量提交响应很慢的地址，仍会占用公共名额。
- **不要原样转发用户提交的 JSON**。SDK 只检查图片地址，不检查其他字段。
- **留够内存**。每个带图请求最多会生成约 `max-payload-bytes` 大小的字符串，内存小的应用请调低它。
- **更新解码库**。解码器是 C 代码，会不断出现新漏洞，请定期更新 `lambda/requirements.in`。用不到的格式可以从 `ALLOWED_FORMATS` 去掉。

## 7. 图片处理的几个细节

- 透明图会铺底色，否则透明区域可能显示成黑色，深色文字就看不见了。浅色图案铺深灰底，其余铺白底。
- 动图只取第一帧。手机照片按 EXIF 方向转正。
- 不支持 SVG。

## 8. 测试

```sh
# Java 单元测试
mvn verify

# Lambda 单元测试
cd lambda && python3.13 -m venv .venv && .venv/bin/pip install --require-hashes -r requirements.txt && .venv/bin/pip install pytest
.venv/bin/python -m pytest

# 端到端：真实图片 + bedrock-mantle 的 openai.gpt-5.6-luna，需要 AWS 凭证，会产生少量费用
IMAGES_READER_LIVE=true mvn verify
```

端到端测试默认在本机 127.0.0.1 上运行同一份 Lambda 代码。设置 `IMAGES_READER_FUNCTION=<函数名>` 则调用已部署的函数。

更新 Lambda 依赖：改 `requirements.in`，然后
`uv pip compile --generate-hashes --python-version 3.13 --python-platform x86_64-manylinux_2_28 requirements.in -o requirements.txt`。

## 9. 发布

推送形如 `v0.1.0` 的 tag，GitHub Actions 会先跑全部单元测试，通过后把 `0.1.0` 发布到 GitHub Packages。端到端测试需要 AWS 凭证，CI 里会自动跳过，打 tag 前请在本地跑一遍。
