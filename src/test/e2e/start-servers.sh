#!/usr/bin/env bash
# Starts two throw-away servers for the e2e tests from target/reconcile-app-*.jar, serving the UI from the source tree.
set -euo pipefail
cd "$(dirname "$0")/../../.."
JAR=$(ls target/reconcile-app-*.jar | head -1)
STATIC="--spring.web.resources.static-locations=file:$PWD/src/main/resources/static/"
TMP=${TMPDIR:-/tmp}
rm -rf "$TMP/recon-e2e-open" "$TMP/recon-e2e-sec"
nohup java -jar "$JAR" --server.port=8081 --recon.work-dir="$TMP/recon-e2e-open" "$STATIC" > "$TMP/recon-e2e-open.log" 2>&1 &
nohup java -jar "$JAR" --server.port=8086 --recon.work-dir="$TMP/recon-e2e-sec" "$STATIC" \
  --recon.security.mode=basic --recon.signoff.four-eyes=true \
  '--recon.security.users[0].name=ana' '--recon.security.users[0].password={noop}pw' '--recon.security.users[0].roles=ANALYST' \
  '--recon.security.users[1].name=apu' '--recon.security.users[1].password={noop}pw' '--recon.security.users[1].roles=APPROVER' \
  '--recon.security.users[2].name=vic' '--recon.security.users[2].password={noop}pw' '--recon.security.users[2].roles=VIEWER' \
  '--recon.security.users[3].name=adm' '--recon.security.users[3].password={noop}pw' '--recon.security.users[3].roles=ADMIN' \
  > "$TMP/recon-e2e-sec.log" 2>&1 &
for port in 8081 8086; do
  for i in $(seq 1 60); do curl -sf "http://localhost:$port/api/me" > /dev/null && break; sleep 1; done
done
echo "servers up on 8081 (security off) and 8086 (basic, four-eyes)"
