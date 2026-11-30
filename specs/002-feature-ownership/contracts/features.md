# Feature 接口契约

写请求使用 `Authorization: Bearer <token>` 和 `Idempotency-Key`。相同身份、路由和请求重试返回原结果。同键异参返回 409。

## 创建 Feature

`POST /api/features` 仅限项目负责人。

| 字段 | 类型 | 必填 | 约束 |
| --- | --- | --- | --- |
| project_id | 字符串 | 是 | 最长 64 |
| owner_member_id | 字符串 | 是 | 项目内有效成员 |
| title | 字符串 | 是 | 去首尾空格，1 至 200 字符 |
| description | 字符串 | 否 | 默认空值 |
| priority | 枚举 | 否 | urgent、high、normal、low，默认 normal |
| repository_id | 字符串 | 否 | 项目内授权仓库，默认项目默认仓库 |
| spec_directory | 字符串 | 否 | 仓库相对路径，默认 `specs/<feature-id>` |

请求示例 `{"project_id":"P-1","owner_member_id":"MEM-A","title":"规范审批"}`。HTTP 201 响应示例以下字段节选 `{"feature_id":"FEAT-…","project_id":"P-1","owner_member_id":"MEM-A","status":"pending_acceptance","version":1}`。

## 接收 Feature

`POST /api/features/{feature_id}/accept` 仅限当前指定负责人。请求 `{"version":1}`，成功返回 HTTP 200 与更新后的 Feature，状态为 `specifying`，版本递增。

## 错误

| HTTP | 场景 |
| --- | --- |
| 401 | 登录凭证无效或已停用 |
| 403 | 当前成员无权操作 |
| 404 | Feature 不存在或不在可见项目内 |
| 409 | 幂等键冲突、版本过期、状态冲突 |
| 422 | 缺少必填字段、负责人或仓库无效、规范目录非法 |
