#!/usr/bin/env bash
set -euo pipefail

suite="$(cd "$(dirname "$0")" && pwd)"
cd "$suite/../../.."
cluster="$(mktemp -d)"
trap 'pg_ctl -D "$cluster/data" -m immediate stop >/dev/null 2>&1 || true; rm -rf "$cluster"' EXIT
port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
initdb -D "$cluster/data" -U fanout_test -A trust --no-locale -E UTF8 >/dev/null
pg_ctl -D "$cluster/data" -l "$cluster/postgres.log" -o "-h 127.0.0.1 -p $port -k ''" -w start >/dev/null
export NETON_FANOUT_TEST_URI="postgresql://fanout_test:local@127.0.0.1:$port/neton_fanout_status_test"
createdb -h 127.0.0.1 -p "$port" -U fanout_test neton_fanout_status_test
for version in 005 010 013 014 015 016 020 022 026 029; do
    psql "$NETON_FANOUT_TEST_URI" -Xq -v ON_ERROR_STOP=1 -f neton-durable/sql/postgresql/V"${version}"__*.sql
done

case "$(uname -s)-$(uname -m)" in
    Darwin-arm64) task=macosArm64Test ;;
    Linux-x86_64) task=linuxX64Test ;;
    Linux-aarch64) task=linuxArm64Test ;;
    *) printf 'Unsupported PostgreSQL test host\n' >&2; exit 1 ;;
esac
./gradlew -I "$suite/test.init.gradle" -Pnetonstream.local=false -Pneton.database.driver=postgres \
    ":neton-durable:$task" --tests neton.durable.OutboxFanOutStatusTest "$@"
