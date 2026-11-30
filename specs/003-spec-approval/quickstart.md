# 规范审批验证

按 [Java 后端启动说明](../005-java-backend/quickstart.md) 启动本地中心服务，从项目根目录运行 `PYTHONDONTWRITEBYTECODE=1 python3 tests/spec_approval_integration.py`。测试自行创建临时 Git 仓库、只读镜像、成员和角色，并验证规范审批历史。接口字段见 [审批契约](contracts/spec-revisions.md)。
