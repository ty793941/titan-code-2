# Spec Kit 基线提交与决策接口

两条写接口要求登录凭据、幂等键和当前 Feature 版本。

| 方法与路径 | 权限 | 请求 | 成功 |
| --- | --- | --- | --- |
| POST /api/features/{feature_id}/spec-revisions | 当前 Feature 负责人 | version、repository_id、commit_sha、spec_path、plan_path、tasks_path | 201，返回待审批修订及最新 Feature 状态 |
| POST /api/features/{feature_id}/spec-revisions/{revision_id}/decision | 修订具名审批人 | version、decision、reason，decision 取 approve 或 reject，退回原因必填 | 200，返回已批准或已退回的修订及最新 Feature 状态 |

三条文件路径须指向 Feature 规范目录中的对应 Markdown 文件。Git 提交使用完整小写对象 ID。身份缺失返回 401，越权返回 403，修订不存在返回 404，状态或版本冲突返回 409，证据字段错误返回 422，授权仓库镜像未准备好返回 503。
