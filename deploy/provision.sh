#!/usr/bin/env bash
set -euo pipefail

# Run as root after uploading app.jar and ai-reader.service to /home/yc-user.
# The provider key is provisioned separately into the protected environment file.
if [[ ${EUID} -ne 0 ]]; then
  echo 'Run this script with sudo.' >&2
  exit 1
fi

if ! swapon --show=NAME --noheadings | grep -qx /swapfile; then
  if [[ ! -f /swapfile ]]; then
    fallocate -l 1G /swapfile
    chmod 600 /swapfile
    mkswap /swapfile
  fi
  swapon /swapfile
fi
if ! grep -qE '^/swapfile[[:space:]]' /etc/fstab; then
  printf '/swapfile none swap sw 0 0\n' >> /etc/fstab
fi

export DEBIAN_FRONTEND=noninteractive
apt-get -o DPkg::Lock::Timeout=180 update
apt-get -o DPkg::Lock::Timeout=180 install -y --no-install-recommends openjdk-21-jre-headless

id aireader >/dev/null 2>&1 || useradd --system --home-dir /opt/ai-reader --shell /usr/sbin/nologin aireader
install -d -o aireader -g aireader -m 750 /opt/ai-reader
install -d -o root -g root -m 700 /etc/ai-reader
install -o aireader -g aireader -m 640 /home/yc-user/app.jar /opt/ai-reader/app.jar
install -o root -g root -m 644 /home/yc-user/ai-reader.service /etc/systemd/system/ai-reader.service

if [[ ! -s /etc/ai-reader/ai-reader.env ]]; then
  echo 'Provision /etc/ai-reader/ai-reader.env with mode 600 before starting the service.' >&2
  exit 1
fi
chmod 600 /etc/ai-reader/ai-reader.env
chown root:root /etc/ai-reader/ai-reader.env
systemctl daemon-reload
systemctl enable ai-reader
systemctl restart ai-reader

for attempt in {1..45}; do
  if curl -fsS --max-time 3 http://127.0.0.1:8080/actuator/health; then
    printf '\n'
    systemctl is-active ai-reader
    exit 0
  fi
  sleep 2
done
systemctl status ai-reader --no-pager
exit 1
