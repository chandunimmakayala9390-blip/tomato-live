#!/usr/bin/env bash
# Dedicated Ubuntu 24.04 x86_64 EC2 host. Run from a trusted checkout.
set -Eeuo pipefail
trap 'echo "Deployment stopped at line $LINENO" >&2' ERR
cd "$(dirname "$0")"
[[ $EUID == 0 && -n ${SUDO_USER:-} && $SUDO_USER != root ]] || { echo 'Run sudo bash deploy.sh as ubuntu'; exit 1; }
source /etc/os-release
[[ $VERSION_ID == 24.04 && $(uname -m) == x86_64 ]]
ip=$(curl -4fsS --max-time 10 https://checkip.amazonaws.com)
[[ $ip =~ ^[0-9]+(\.[0-9]+){3}$ ]]
echo "Confirm this is your associated Elastic IP: $ip"
read -rp 'Type the Elastic IP to continue: ' confirm
[[ $ip == "$confirm" ]]
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y openjdk-25-jdk-headless redis-server rabbitmq-server snapd openssl ca-certificates
install -d /usr/share/postgresql-common/pgdg
key=/usr/share/postgresql-common/pgdg/apt.postgresql.org.asc
curl -fsSL https://www.postgresql.org/media/keys/ACCC4CF8.asc -o "$key"
echo "deb [signed-by=$key] https://apt.postgresql.org/pub/repos/apt noble-pgdg main" >/etc/apt/sources.list.d/pgdg.list
apt-get update
apt-get install -y postgresql-17
systemctl enable --now postgresql redis-server rabbitmq-server
java_home=/usr/lib/jvm/java-25-openjdk-amd64
sudo -Hu "$SUDO_USER" env JAVA_HOME="$java_home" MAVEN_OPTS=-Xmx768m sh ./mvnw -Dmaven.test.skip=true clean package
jar=(target/tomato-live*.jar)
[[ ${#jar[@]} == 1 && -s ${jar[0]} ]]

id tomato-live >/dev/null 2>&1 || useradd --system --user-group --home-dir /opt/tomato-live --shell /usr/sbin/nologin tomato-live
cfg=/etc/tomato-live
install -d -m 750 -g tomato-live "$cfg" /opt/tomato-live
envfile=$cfg/server.env
psql_admin() { (cd / && sudo -u postgres psql -X -p 5432 -v ON_ERROR_STOP=1 "$@"); }
if [[ ! -f $envfile ]]; then
  [[ -z $(psql_admin -Atc "SELECT 1 FROM pg_database WHERE datname='tomato_live'") ]] || { echo 'Existing database without server.env. Restore configuration first.'; exit 1; }
  read -rsp 'Gemini API key: ' gemini; echo
  read -rsp 'Admin password: ' admin; echo
  [[ -n $gemini && -n $admin && $admin != *"'"* && $gemini != *"'"* ]] || { echo "Use nonempty values without single quotes"; exit 1; }
  (
    umask 077
    cat >"$envfile.tmp" <<ENV
DB_URL=jdbc:postgresql://127.0.0.1:5432/tomato_live
DB_USERNAME=tomato_app
DB_PASSWORD=$(openssl rand -hex 24)
JWT_SECRET=$(openssl rand -base64 48)
JWT_EXPIRATION_MS=3600000
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test
EVAL_ENDPOINTS_ENABLED=true
REDIS_HOST=127.0.0.1
REDIS_PORT=6379
RABBITMQ_HOST=127.0.0.1
RABBITMQ_PORT=5672
RABBITMQ_USERNAME=tomato_app
RABBITMQ_PASSWORD=$(openssl rand -hex 24)
GEMINI_API_KEY='$gemini'
GEMINI_MODEL=gemini-3.5-flash-lite
ADMIN_EMAIL=admin@tomato.local
ADMIN_NAME='Tomato Admin'
ADMIN_PASSWORD='$admin'
ENV
    mv "$envfile.tmp" "$envfile"
  )
  unset gemini admin
fi
dbpass=$(sed -n 's/^DB_PASSWORD=//p' "$envfile")
mqpass=$(sed -n 's/^RABBITMQ_PASSWORD=//p' "$envfile")
[[ $dbpass =~ ^[a-f0-9]{48}$ && $mqpass =~ ^[a-f0-9]{48}$ ]]
if [[ -z $(psql_admin -Atc "SELECT 1 FROM pg_roles WHERE rolname='tomato_app'") ]]; then
  psql_admin <<<"CREATE ROLE tomato_app LOGIN PASSWORD '$dbpass';"
fi
if [[ -z $(psql_admin -Atc "SELECT 1 FROM pg_database WHERE datname='tomato_live'") ]]; then
  psql_admin -c 'CREATE DATABASE tomato_live OWNER tomato_app'
fi
db() { PGPASSWORD="$dbpass" psql -X -h 127.0.0.1 -U tomato_app -d tomato_live -v ON_ERROR_STOP=1 "$@"; }
if [[ $(db -Atc "SELECT count(*) FROM pg_tables WHERE schemaname='public'") == 0 ]]; then
  db -1 -f - <database/schema.sql
fi
[[ $(db -Atc "SELECT count(*) FROM pg_tables WHERE schemaname='public' AND tablename IN ('customers','order_items','orders','payment_webhook_events','payments','restaurants','rider_offers','riders','users')") == 9 ]]
rabbitmqctl list_users -q | awk '{print $1}' | grep -x tomato_app >/dev/null || rabbitmqctl add_user tomato_app "$mqpass"
rabbitmqctl set_permissions -p / tomato_app '.*' '.*' '.*'
unset dbpass mqpass

snap list certbot >/dev/null 2>&1 || snap install --classic certbot
if [[ ! -s /etc/letsencrypt/live/$ip/fullchain.pem ]]; then
  /snap/bin/certbot certonly --standalone --preferred-profile shortlived --ip-address "$ip" --cert-name "$ip"
fi
hook=/etc/letsencrypt/renewal-hooks/deploy/tomato-live
install -d "$(dirname "$hook")"
echo "$ip" >"$cfg/ip"
cat >"$hook" <<'HOOK'
#!/bin/bash
set -eu
dir=/etc/tomato-live
[[ $RENEWED_LINEAGE == "/etc/letsencrypt/live/$(cat "$dir/ip")" ]] || exit 0
for f in privkey fullchain; do
  install -m 640 -g tomato-live "$RENEWED_LINEAGE/$f.pem" "$dir/$f.pem.new"
done
for f in privkey fullchain; do mv "$dir/$f.pem.new" "$dir/$f.pem"; done
HOOK
chmod 750 "$hook"
RENEWED_LINEAGE="/etc/letsencrypt/live/$ip" "$hook"
systemctl start snap.certbot.renew.timer
systemctl is-enabled snap.certbot.renew.timer
cat >/opt/tomato-live/application.properties <<'PROPS'
server.port=443
server.ssl.enabled=true
server.ssl.bundle=webserver
spring.ssl.bundle.pem.webserver.reload-on-update=true
spring.ssl.bundle.pem.webserver.keystore.certificate=file:/etc/tomato-live/fullchain.pem
spring.ssl.bundle.pem.webserver.keystore.private-key=file:/etc/tomato-live/privkey.pem
PROPS
cat >/etc/systemd/system/tomato-live.service <<UNIT
[Unit]
Description=Tomato Live evaluation API
After=network-online.target postgresql.service redis-server.service rabbitmq-server.service
Wants=network-online.target postgresql.service redis-server.service rabbitmq-server.service
StartLimitIntervalSec=0

[Service]
User=tomato-live
WorkingDirectory=/opt/tomato-live
EnvironmentFile=$envfile
ExecStart=$java_home/bin/java -Xmx1400m -jar /opt/tomato-live/app.jar
AmbientCapabilities=CAP_NET_BIND_SERVICE
NoNewPrivileges=true
PrivateTmp=true
Restart=always
RestartSec=10

[Install]
WantedBy=multi-user.target
UNIT
install -m 644 "${jar[0]}" /opt/tomato-live/app.jar.new
mv /opt/tomato-live/app.jar.new /opt/tomato-live/app.jar
systemctl daemon-reload
systemctl enable tomato-live
systemctl restart tomato-live
for attempt in {1..60}; do
  if curl --noproxy '*' --connect-to "$ip:443:127.0.0.1:443" -fs --max-time 4 "https://$ip/v3/api-docs" >/dev/null; then
    echo "Local HTTPS ready. Verify https://$ip/docs from another network."
    exit 0
  fi
  sleep 2
done
echo 'HTTPS startup failed. Inspect sudo journalctl -u tomato-live -n 60'
exit 1
