# NeoProtect 1.0.0（源码恢复版）

面向 Minecraft 1.21.1、NeoForge 21.1.219 的服务端操作审计与回滚 Mod。源码入口：`src/main/java/dev/neoprotect/NeoProtect.java`。

使用 JDK 21 在项目根目录执行 `./gradlew clean build`（本机依赖已缓存，可加 `--offline`）。产物：`build/libs/neoprotect-1.0.0.jar`。

## 恢复来源

使用 Vineflower 1.10.1 从 MFMC R1.8 的 `neoprotect-1.0.0.jar` 反编译，R1.7 中的副本与其相同。原包 SHA-256：`4f0c11ba906ea333b02c1d12ca24e868f15c9a8b57d0257562e5afa91c7671b5`。

Gradle 工程为重新搭建，修复了反编译产生的泛型问题。原包内的 MIT 许可证、模组元数据、语言文件和嵌入的 SQLite JDBC 3.46.1.3 均按原样保留。注释、部分局部变量名、原始构建脚本与 Git 历史无法从成品包复原。

## 验证范围

恢复时已通过离线干净构建。39 个类的名称、公开及受保护的 API 与原包一致，非类文件内容相同。临时 SQLite 数据库已验证写入、查询、回滚标记、恢复标记及重新打开后的持久化。

未验证游戏内行为。原包包含 `NeoProtectGameTests`，但未包含其引用的 `neoprotect/empty` 测试结构；普通 `build` 不会执行该 GameTest。请先用独立测试存档验证，再考虑替换服务器上的版本。
