#!/usr/bin/env sh
# Start script for Unix servers (no container). Usage:
#   bin/recon.sh                      start the server (foreground)
#   bin/recon.sh --cli --setup=x.json --out=out    run one reconciliation headless (exit 0/1/2)
# Settings: put an application.properties next to the jar or under $RECON_HOME/config/, or pass --key=value.
RECON_HOME=${RECON_HOME:-$(cd "$(dirname "$0")/.." && pwd)}
JAR=${RECON_JAR:-$(ls "$RECON_HOME"/target/reconciliation-lens-*.jar "$RECON_HOME"/reconciliation-lens-*.jar 2>/dev/null | head -1)}
[ -z "$JAR" ] && { echo "reconciliation-lens jar not found; build with: mvn -DskipTests package" >&2; exit 2; }
JAVA_OPTS=${JAVA_OPTS:-"-Xmx8g -XX:+ExitOnOutOfMemoryError"}
cd "$RECON_HOME" || exit 2
exec java $JAVA_OPTS -jar "$JAR" --spring.config.additional-location=optional:file:"$RECON_HOME"/config/ "$@"
