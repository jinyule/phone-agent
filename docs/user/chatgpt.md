# 用 ChatGPT 套餐

> **App 里还没有 ChatGPT 登录入口。** 现在到"模型"页只能用 API Key 添加服务商。这一页先说明用 ChatGPT 套餐的原理；入口提供以后，再补上操作步骤。

## 原理

PhoneAgent 用的是 OpenAI 的"Sign in with ChatGPT"令牌共享（token sharing）：你在 OpenAI 的登录页登录 ChatGPT，并同意 PhoneAgent 使用你的套餐，OpenAI 发给 PhoneAgent 一份令牌，PhoneAgent 凭它用你 ChatGPT 套餐里的额度调用模型，不用另外申请 API Key。PhoneAgent 本身免费。这个机制目前还是 OpenAI 的预览版，OpenAI 可能改动它的规则。

- 登录页用你的默认浏览器打开，不在 PhoneAgent 里输入 ChatGPT 的密码。登录完成后，浏览器把结果转回手机本机 127.0.0.1 上临时开的一个端口，登录结束就关掉。
- 每次新的登录都会在 OpenAI 那边建一个新的注册，并在你的 ChatGPT 设置里留下一个 PhoneAgent 的连接；不用的连接可以在 ChatGPT 设置里断开。
- 请求计入你的 ChatGPT 套餐。在 ChatGPT 的设置里可以查看 PhoneAgent 的用量，并给它设每周上限（https://chatgpt.com/settings/usage ）。Plus 套餐的 5 小时限额由所有用 ChatGPT 套餐的 App 共用，在别的 App 里用得多，PhoneAgent 能用的就少。

## 隐私

- 令牌只存在这台手机上，用 Android Keystore 加密，不进备份，不进任务记录（session 日志），也不写进系统日志。PhoneAgent 自己发出令牌的请求，只发往 OpenAI 的登录服务（auth.openai.com）和 OpenAI API（api.openai.com）。
- 在已有的登录上再次登录时，登录页的地址里可能带着上次登录得到的 ID 令牌（`id_token_hint`）和你已验证的邮箱（`login_hint`），让 OpenAI 跳过选账号这一步。这个地址由你的浏览器打开，所以浏览器会拿到这两样；PhoneAgent 自己不把这个地址写进日志。新的登录两样都不带。
- 每台手机有一个本机标识，登录时发给 OpenAI，用来区分设备。它不是密码，也不含你的身份信息；清除 App 数据或重装以后会换一个。
- 任务记录默认不上传。
