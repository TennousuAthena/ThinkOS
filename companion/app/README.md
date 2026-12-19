# ThinkOS 伙伴

## 构建本机签名的 macOS 版本

在仓库外的 `~/.config/thinkos/mac-signing.xcconfig` 中配置本机 Apple Development 证书所属团队。使用同一证书和应用标识重建，登录钥匙串可以识别更新后的伙伴。

```xcconfig
DEVELOPMENT_TEAM[sdk=macosx*][config=Release] = <本机团队标识>
CODE_SIGN_IDENTITY[sdk=macosx*][config=Release] = Apple Development
CODE_SIGN_STYLE[sdk=macosx*][config=Release] = Manual
```

在本目录执行以下命令。当前 Release 的沙盒权限支持在本机运行，无需嵌入 provisioning profile。首次使用签名私钥时，macOS 可能要求持有人授权。

```sh
XCODE_XCCONFIG_FILE="$HOME/.config/thinkos/mac-signing.xcconfig" flutter build macos --release
```

macOS 和 iOS 共用新的钥匙串服务名 `moe.kiwi.thinkosCompanion.pairing`。首次启动会创建新的伙伴身份，原来已配对的设备需要重新配对。旧服务的条目留在原处。Flutter 集成测试在测试入口使用内存凭据。
