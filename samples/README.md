# 示例

| 目录 | 适合 |
|---|---|
| [`spring-boot`](spring-boot) | Spring Boot + langchain4j，只加依赖和配置 |
| [`langchain4j`](langchain4j) | 只用 langchain4j，同步和流式 |
| [`plain-http`](plain-http) | 其他任何 HTTP 客户端，自己处理 OpenAI JSON |

每个目录都是独立的 Maven 项目，可以单独复制出去用。需要 JDK 17+。

## 准备

1. 按[主文档](../README.md#1-部署-lambda)部署 Lambda，并给运行示例的 AWS 身份挂上 `InvokePolicyArn`。
2. 按[主文档](../README.md#2-接入)配好 GitHub Packages 的 token。或者先在仓库根目录执行 `mvn install`，再给下面的命令加上 `-Dimages-reader.version=<根目录 pom.xml 里的版本>`。
3. 设置环境变量：

```sh
export AWS_REGION=us-west-2
export OPENAI_BASE_URL=https://bedrock-mantle.us-west-2.api.aws/openai/v1   # 或你的 OpenAI 兼容网关
export OPENAI_API_KEY=...                                                    # Bedrock API key 或网关的 key
export OPENAI_MODEL=openai.gpt-5.6-luna
export IMAGES_READER_FUNCTION=images-reader                                  # 可省略
```

## 运行

```sh
cd samples/plain-http && mvn compile exec:java -Dexec.args="https://example.com/cat.jpg"
cd samples/langchain4j && mvn compile exec:java -Dexec.args="https://example.com/cat.jpg"
```

不写 `-Dexec.args` 就用一张默认图片。

```sh
cd samples/spring-boot && mvn spring-boot:run

curl -s http://127.0.0.1:8080/ask -H 'Content-Type: application/json' \
  -d '{"question":"图里有什么？","images":["https://example.com/cat.jpg"]}'
```

Spring Boot 示例没有登录认证，所以只监听本机地址。放到自己的服务里时，请先加上认证和按用户限流。
