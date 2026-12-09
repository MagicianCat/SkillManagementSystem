# 外部角色资源接入

外部平台通过 `POST /api/integration/v1/resources/push` 提交 multipart 请求，`metadata` 使用原有字段，ZIP 部件名与资源的 `fileKey` 一致。后端通过 `EXTERNAL_RESOURCE_API_KEYS_JSON` 配置来源系统和 API Key 的映射。默认每来源每分钟 60 个请求，单批 20 个资源、单 ZIP 50 MiB、整个请求 200 MiB。入口网关和 Servlet multipart 上限应与接收预算匹配。

接收响应中的 `created`、`updated`、`unchanged` 和 `failed` 表示原包和任务的持久化结果。发布结果通过管理端任务和角色更新批次查看。

| 类型 | 接收后的行为 |
| --- | --- |
| `SKILL` | 自动校验、构建并发布到全平台。已绑定来源沿用 Skill Key。新 Skill 无阶段字段时使用 `other.general`。 |
| `DOCUMENT` | 校验整包结构，逐篇发布 Markdown 为全平台根 Wiki。按来源、资源 ID 和文件路径复用目标。 |
| `RULES`、`CONTEXT` | 保存原始 ZIP，支持查询和下载。 |
| `ASDM-TOOL` | 自动发布平台 Wiki、内层工具 ZIP 的登录下载入口及工具集分类映射。后续版本复用同一篇 Wiki，保留历史资产。 |

同一来源和资源 ID 可以转换类型。历史版本保留原类型、原包和已发布产物。旧代次任务由新代次取代，旧 Wiki 在脱离当前同步关系后仍可从普通 Wiki 入口访问。仅增加角色关联时复用既有任务与目标。纯重复推送不重试终态失败任务，也不触发新的结果卡。先前只接收入库且没有任务的 ASDM 在首次重推时补齐当前代次任务。

## 角色资源全量快照

推送的 `resources` 是该角色当前的完整资源清单。资源 ID 在同一清单中必须唯一。全部接收成功且是该角色的最新代次时，系统才应用关联差异。省略某项会停用该角色的关联，空数组会停用该角色的全部关联。接收部分失败会保留已有角色关联，并在历史中记录失败明细。

资源在失去最后一个有效角色引用时从平台目录和普通用户下载入口下架，历史原包和发布记录保留。后续完整快照重新包含该资源时可恢复关联并复用原包。修改调用前请确认上游发送的是完整清单，原先只推变更项的集成需要一并附上仍然有效的资源。

管理员可在「外部资源接入」查看角色关联、平台可用状态和快照历史。也可使用 `GET /api/v1/external-role-resource-snapshots?roleId={id}` 查询快照列表，使用 `GET /api/v1/external-role-resource-snapshots/{id}` 查询接收明细。

## DOCUMENT 分类与 Skill 关联

文档发布按 ZIP 内 Markdown 的文件名依次匹配以下规则，目录名不参与匹配。

| 文件名 | 知识分类 | Skill 关联 |
| --- | --- | --- |
| 包含「技能使用文档」 | Skill 与工具 | 关联相关角色的全部全平台 Skill。等待同批接收及相关 Skill 发布。共享文档合并已启用角色的 Skill。 |
| 包含 `CONTEXT`，大小写不敏感 | 项目上下文 | 清空关联。 |
| 包含 `RULES`，大小写不敏感 | 规约 | 清空关联。 |
| 其他 | 企业内部知识 | 新文档无关联，已有文档保留原关联。 |

若相关 Skill 发布失败，「技能使用文档」条目记录失败，包内其他文档继续发布。

## 运维入口

- `GET /api/v1/external-auto-publish-jobs/{id}` 查看任务、条目和执行记录。超级管理员通过 `POST /api/v1/external-auto-publish-jobs/{id}:retry` 重试最新代次的失败条目。
- `GET /api/v1/external-role-update-batches/{id}` 查看角色批次、最终结果和飞书投递。飞书使用同角色默认 10 秒静默、30 秒最长窗口，等待本批任务终态后为每位超级管理员生成一条结果通知。
- `GET /api/v1/external-auto-publish-compensation?sourceSystem=...` 查看历史补发候选。超级管理员通过 `POST /api/v1/external-auto-publish-compensation` 提交 `sourceSystem` 和明确的 `resourceIds`。候选查询不写数据，补发继续使用相同的发布门禁与人工修订检查。
- ASDM 自动发布依赖 `ASDM_TOOL_DOWNLOAD_BASE_URL` 生成登录下载链接。Wiki 有人工正文修订或已归档时，任务记录冲突并保留原 Wiki。管理员可通过 `asdm-tool:refresh-link` 重建当前链接。只有对应 Wiki 活动且全平台可见时，登录用户才可下载资产。

## 启用与暂停

迁移前排空旧 Skill/Wiki/ASDM 批任务并停止旧版接收节点，随后执行 Flyway 迁移。自动发布默认开启，可通过 `INTEGRATION_EXTERNAL_AUTO_PUBLISH_SOURCE_SYSTEMS` 限定灰度来源。自动来源的旧 Skill/Wiki/ASDM 手工发布接口返回 `AUTO_PUBLICATION_ENABLED`。未发布存量默认保留，由管理员按来源提交补偿。

设置 `INTEGRATION_EXTERNAL_AUTO_PUBLISH_WORKER_ENABLED=false` 可暂停认领任务，接收继续持久化新任务。类型转换与结果卡分别由 `INTEGRATION_EXTERNAL_TYPE_CHANGE_ENABLED` 和 `INTEGRATION_EXTERNAL_ROLE_UPDATE_CARD_ENABLED` 控制。飞书投递还依赖现有飞书事件配置和有效的管理员 Open ID。


## 全流程助手

全流程助手使用支持资源协议 v2 的 DSH runtime，自主解析角色、查找资源并提交交付清单。技能、描述 Wiki 和 ASDM 使用现有可见性。各接入来源的规约和上下文原包按现有角色可见性提供。下载时重验会话所有者、角色和版本。描述 Wiki 与原包分别交付。

同步部署新版 Java 后端、DSH runtime 和 Web。`AGENT_RETRIEVAL_RESOURCE_PROTOCOL_V2=false` 可临时使用 schema 4 的旧交付协议。
