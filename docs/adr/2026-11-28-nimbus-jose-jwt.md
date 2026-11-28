# ChatGPT 登录的 ID 令牌用 nimbus-jose-jwt 验签，库只做 RS256 和 JWK 转换

- 日期：2026-11-28
- 状态：采纳

## 背景

ChatGPT 登录（`docs/design/model-layer.md` 的 ChatGPT 套餐一节）在客户端核对 ID 令牌：签名是 RS256，公钥来自 issuer 的 JWKS。这段代码在 `core.model.chatgpt`，约束是：

- `core` 是纯 JVM 模块，跑在 Android API 30 以上，依赖面越小越好；
- 验签是安全边界，签名和密钥格式不想自己从头写；
- 库要还在维护，已知漏洞已修，许可和本项目的 Apache-2.0 兼容；
- 库的默认行为不能替我们做决定：取哪个 URL 的密钥、认哪些 claim、宽限多少，都要由应用层定。

## 决定

`core` 加一个 `implementation` 依赖 `com.nimbusds:nimbus-jose-jwt:10.10`，只进 `core`。

只用它的三样东西：

- `RSAKey.parse(...).toRSAPublicKey()`：把 JWKS 里的一个 JWK 转成 RSA 公钥（`Jwks.kt`）；
- `Base64URL` 加 `JWSObject(header, payload, signature).verify(RSASSAVerifier(key))`：对已经拆好的三段做 RS256 验签（`IdTokenVerifier.kt`）；
- 它抛的 `JOSEException` 一律当成验不了。

其余都在应用层做，不靠库的默认值：

- compact 形式自己拆，base64url 必须规范；头里只认 `alg=RS256` 和 `kid`（`typ` 只能是 `JWT`），带 `jku`、`jwk`、`x5u`、`x5c` 这类远端或内嵌密钥的头、`crit` 这类扩展一律拒绝；
- 头和 payload 先过严格 JSON（重复成员、非 UTF-8、过深的嵌套都拒绝），再交给验签；
- iss、aud、azp、exp、iat、nbf、auth_time、nonce、at_hash 自己核对，时间宽限是带校验的配置；
- JWKS 用自己的 OkHttp 客户端取（只发往 issuer，限大小），缓存和未知 kid 的重取频率自己管。

不用库的 JWE、`RemoteJWKSet` 这类远程取密钥的类，也不用 JWT 处理器（`DefaultJWTProcessor`）。

依赖的情况（10.10，2026-09-17 发布）：

- 许可：Apache-2.0。
- 运行时没有必需的传递依赖。Gson 和 JCIP 注解改名后打进了 jar（`com.nimbusds.jose.shaded.*`）；POM 里的 BouncyCastle 和 Tink 都是 optional。jar 约 823 KiB。
- 已知漏洞：CVE-2025-53864（深层嵌套 JSON 导致 DoS，10.0.2 修复）、CVE-2023-52428（PBES2 的 p2c 导致 DoS，9.37.2 修复），10.10 都不受影响。
- Android 上有大规模使用方：Microsoft 的 MSAL Android 依赖它。
- 校验文件（`gradle/verification-metadata.xml`）里只多了它的 jar 和 POM 两条。

## Alternatives considered

- **用 `java.security` 自己写 RS256 验签和 JWK 解析。** 不加依赖，但要自己处理 JWK 的 `n`/`e` 解码、密钥长度、签名格式和各种畸形输入，都是容易出错又难测全的地方；验签是这条登录线上最关键的一步，宁可用一个被广泛使用、持续修漏洞的实现。
- **jose4j 0.9.7。** 功能够用，已知漏洞（CVE-2024-29371、CVE-2023-51775、CVE-2023-31582）也都已修。但它在 compile 范围依赖 slf4j-api，Android 上没有绑定，会退化成 NOP 并打警告；也没找到同等规模的 Android 使用方。
- **完全交给库（`DefaultJWTProcessor` 加 `RemoteJWKSet`）。** 代码最少，但取密钥的地址、缓存、claim 规则和宽限都变成库的默认值，和上面"应用层自己定"的要求冲突，所以只用它最底下的验签和密钥转换。

## 后果

- 多一个运行时依赖（jar 约 823 KiB；APK 的实际增量没有量过，R8 会裁掉用不到的部分）。升级它要按 AGENTS.md §2 用全新的 Gradle 目录重新生成校验文件。
- 我们只用到它很小的一部分，换库的成本低：替换面就是上面列的三样。
- API 30 上的实际运行在真机测试里确认；如果 R8 或老系统上出问题，或者它停止维护、出现影响 RS256 验签或 JWK 解析的漏洞而迟迟不修，重新评估（首选退回 `java.security` 自己实现这两步）。
