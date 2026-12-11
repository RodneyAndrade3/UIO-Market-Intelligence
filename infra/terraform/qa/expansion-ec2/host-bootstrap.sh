#!/bin/bash
set -euo pipefail
for tool in docker aws python3 openssl iptables curl; do command -v "$tool" >/dev/null; done
if systemctl cat ecs.service >/dev/null 2>&1; then
  systemctl disable --now ecs.service
fi
systemctl enable --now docker.service amazon-ssm-agent.service
