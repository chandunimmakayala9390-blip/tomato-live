# Tomato Live on EC2

Use a dedicated Ubuntu 24.04 x86-64 server with an associated Elastic IPv4 address and a sudo-capable ubuntu account. This deployment is for synthetic evaluation data only. Anyone can mint evaluation actors and sign mock payments with the published test secret. Monitor usage, including Gemini quota.

## First deployment

1. In the EC2 security group allow TCP 22 from your current public IPv4 /32, TCP 443 from the internet and TCP 80 from the internet for certificate issuance and renewal. Leave 8080, 5432, 6379, 5672 and all other service ports closed. Keep the Elastic IP associated.
2. SSH to the Elastic IP. Run the following on EC2.

```bash
sudo apt update
sudo apt install -y git curl wget unzip
git clone https://github.com/chandunimmakayala9390-blip/tomato-live.git
cd tomato-live
sudo bash deploy.sh
```

3. Confirm the Elastic IP, enter a fresh Gemini key and a unique admin password privately (single line, no single quotes). Review Certbot's registration prompts and terms. The admin email is admin@tomato.local. No local .env is needed. Keep secrets out of Git, screenshots and logs.
4. Open https://YOUR_ELASTIC_IP/docs on a different network. Use https://YOUR_ELASTIC_IP as the simulator base URL. See TESTING.md for the API, AI and load checks. Verify tracking events and ETA during movement. Local startup alone does not verify public access.

## Operation

The installer uses Ubuntu OpenJDK 25, PostgreSQL 17 from PGDG, Redis, RabbitMQ and the Certbot snap. It builds as the SSH user without running tests. Only an empty public schema is initialized. Back up PostgreSQL before updates. Existing installations require separate migrations if the schema changes.

Root owns /etc/tomato-live/server.env (mode 600). Database, broker and JWT secrets are generated once. Preserve this file across deployments. To replace the Gemini key use sudoedit /etc/tomato-live/server.env and restart the service. Bootstrap credentials apply to new admins only.

Spring Boot serves HTTPS directly on 443. Port 80 serves only Certbot challenges. The [short-lived IP certificate](https://letsencrypt.org/2026/03/11/shorter-certs-certbot/) needs automatic renewal. The snap timer runs Certbot and the deploy hook copies renewed PEM files for [Tomcat hot reload](https://docs.spring.io/spring-boot/reference/features/ssl.html). Check renewal before submission.

```bash
sudo systemctl status tomato-live postgresql redis-server rabbitmq-server --no-pager
sudo journalctl -u tomato-live -n 60 --no-pager
sudo systemctl list-timers snap.certbot.renew.timer
sudo /snap/bin/certbot renew --dry-run
sudo /snap/bin/certbot certificates
```

For updates run git pull --ff-only then sudo bash deploy.sh from the checkout. This restarts the API and interrupts active SSE connections. If issuance fails, verify the IP and inbound port 80 before retrying. For startup errors inspect the journal and dependency status first.

Before submission verify recovery after a planned reboot and SSH disconnect. Configure an independent HTTPS monitor for /v3/api-docs with downtime and certificate expiry alerts. Check the served certificate after the first renewal. Monitor AWS credit balance, plan expiry and disk usage. A single server has no automatic failover.

After evaluation, save needed backups, terminate the instance, check for retained volumes and release the Elastic IP when no longer needed. Revoke dedicated API credentials.
