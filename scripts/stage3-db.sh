#!/usr/bin/env bash
set -euo pipefail
umask 077

root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"

usage() {
    cat >&2 <<'EOF'
用法
  bash scripts/stage3-db.sh backup  <本地 Compose 项目> <环境文件> <新备份文件>
  bash scripts/stage3-db.sh restore <来源 Compose 项目> <隔离 Compose 项目> <环境文件> <备份文件>
  bash scripts/stage3-db.sh upgrade <本地 Compose 项目> <环境文件> <新备份文件>
EOF
    exit 2
}

fail() {
    printf '%s\n' "$*" >&2
    exit 1
}

check_project() {
    [[ "$1" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || fail 'Compose 项目名无效'
}

select_project() {
    check_project "$1"
    [[ -r "$2" ]] || fail '环境文件不可读'
    compose=(docker compose --env-file "$2" --project-name "$1"
        -f "$root/dashboard/deployment/docker-compose.yml"
        -f "$root/dashboard/deployment/docker-compose.frontend.yml")
}

backup() {
    local destination="$1"
    local staging
    [[ ! -e "$destination" && ! -L "$destination" ]] || fail '备份目标已经存在'
    staging="$(mktemp "${destination}.partial.XXXXXXXX")"
    "${compose[@]}" exec -T db sh -c \
        'exec pg_dump -w --format=custom --no-owner --no-acl -U "$POSTGRES_USER" -d "$POSTGRES_DB"' > "$staging"
    "${compose[@]}" exec -T db pg_restore --list < "$staging" >/dev/null
    mv -n -- "$staging" "$destination"
    [[ ! -e "$staging" ]] || fail '备份目标在创建期间被占用'
    printf '已创建并校验数据库备份 %s\n' "$destination"
}

restore() {
    local archive="$1"
    [[ -f "$archive" && -r "$archive" ]] || fail '备份文件不可读'
    # 独立项目只启动数据库，避免应用迁移先写入恢复目标。
    "${compose[@]}" up -d --wait db
    "${compose[@]}" exec -T db pg_restore --list < "$archive" >/dev/null
    "${compose[@]}" exec -T db sh -c 'exec psql -X -w -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
    ) THEN
        RAISE EXCEPTION '恢复目标的 public schema 已包含对象';
    END IF;
END;
$$;
SQL
    "${compose[@]}" exec -T db sh -c \
        'exec pg_restore -w --single-transaction --exit-on-error --no-owner --no-acl -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < "$archive"
    printf '已将备份恢复到独立的 Compose 数据库\n'
}

case "${1:-}" in
    backup)
        [[ "$#" == 4 ]] || usage
        select_project "$2" "$3"
        backup "$4"
        ;;
    restore)
        [[ "$#" == 5 ]] || usage
        check_project "$2"
        target="$3"
        [[ "$2" != "$target" ]] || fail '来源和恢复目标须使用不同的 Compose 项目'
        select_project "$target" "$4"
        restore "$5"
        ;;
    upgrade)
        [[ "$#" == 4 ]] || usage
        select_project "$2" "$3"
        backup "$4"
        # 已退出的旧迁移容器可能复用同一镜像，需要对当前脚本逐次执行。
        "${compose[@]}" run --rm migrate
        "${compose[@]}" up -d --build --wait
        printf '当前应用已通过 Compose 健康检查。升级前备份在 %s\n' "$4"
        ;;
    *) usage ;;
esac
