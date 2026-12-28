# 开发说明

## 测试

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

## 更新 Lambda 依赖

改 `requirements.in`，然后
`uv pip compile --generate-hashes --python-version 3.13 --python-platform x86_64-manylinux_2_28 requirements.in -o requirements.txt`。

## 发布

推送形如 `v0.1.0` 的 tag，GitHub Actions 会先跑全部单元测试，通过后把 `0.1.0` 发布到 GitHub Packages。端到端测试需要 AWS 凭证，CI 里会自动跳过，打 tag 前请在本地跑一遍。
