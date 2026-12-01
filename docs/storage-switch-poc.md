# 对象存储停机切换

研枢后端继续通过 `ObjectStoragePort` 访问对象。默认实例为 `minio`，原有 `MINIO_*` 环境变量继续生效。独立 agent 进程与主进程共用业务库时，本次验证采用单进程运行。V155 为每个 MySQL 库记录一个 dataset 的 active 实例、物理身份、generation 和切换历史。

## 本地隔离验证

1. 为 PoC 建立独立 MySQL 库、专用 MinIO 桶和空的专用 COS 测试桶。访问个人公有云时使用回环地址的 MinIO 和已批准的合成数据。默认使用 `poc-` 开头的专用桶。既有本机桶的全部内容已获准上传时，可用 `STORAGE_SYNTHETIC_MINIO_BUCKET` 显式登记确切源桶名。
2. 首次以 MinIO 启动。配置 `STORAGE_DATASET_ID` 为稳定 ID，`STORAGE_NEW_DATASET=true`，`STORAGE_ACTIVE_INSTANCE=minio`。保持原 MINIO 凭证注入方式，通过正常业务接口或测试工具写入合成对象。
3. 停掉同 dataset 的所有写者并备份。保留 MINIO 和 COS 两套本地凭证，设置 `STORAGE_SYNTHETIC_POC=true`、`STORAGE_ENROLL_TARGET=cos-public`、`STORAGE_ACTIVE_INSTANCE=cos-public`，再启动服务。首次登记目标必须为空，填写登记值即确认目标是本 dataset 的独立专用物理桶。实例别名可能指向同一物理桶，由部署人核对。
4. 反切前再次停掉所有写者。设置 `STORAGE_ACTIVE_INSTANCE=minio`。确认目标归属和备份后，可设置 `STORAGE_ALLOW_TARGET_PRUNE=true`，允许移除仅存在于已登记目标的对象。空源对非空目标始终被阻断。
5. 检查日志中的 `storage.switch.committed` 及新 generation，核对业务读写。普通重启只有 `storage.bootstrap.ready`，不会枚举整个桶。

COS 需对测试桶授予 `HeadBucket` 和 `GetBucket`，以及对实际业务 Key 授予 HEAD、GET、PUT 和 DELETE。TCE 复用 COS Adapter，通过完整 bucket host 和 service host 配置自定义 EndpointBuilder。生产配置应指定 `STORAGE_DEPLOYMENT_ENVIRONMENT=production` 或使用 `prod` / `production` profile，并设置 `STORAGE_ALLOWED_INSTANCES`。生产分类会拒绝个人公有云实例。

## 排查与复跑

- 失败时业务进程退出，`storage_runtime_state` 中的 active 实例继续作为权威源。修复后用相同目标重启会重新扫描。改回 active 会复核源引用并取消 pending。
- 保留本地 `storage_switch_run` 日志和 MySQL 状态用于定位。记录中包含对象数、复制、跳过、删除、已校验数量及脱敏错误。MySQL 运行锁一直持有到 Spring Context 关闭。
- 单元测试可运行 `mvn -Dtest=StorageMirrorTest test`。独立 Adapter 合约测试仅在 `STORAGE_LIVE_TEST=true` 时运行，需提供专用 `MINIO_BUCKET`、`MINIO_SECRET_KEY`（需要时提供 `MINIO_ACCESS_KEY`）和本地 `COS_*`。执行 `mvn -Dtest=StorageBackendLiveTest test`。
- PoC 同步串行处理，清单最多 100,000 个对象，单个同步对象最多 512 MiB。Java 进程中止后请核对受限 spool 目录中的孤立临时文件。超过上述范围、生产多进程、公司 TCE 和实际业务桶的完整回归需单独验收。
