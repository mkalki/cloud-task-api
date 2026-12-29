#!/usr/bin/env bash
# Port checklist for the EC2 host. Run it from YOUR machine, not from the host, so it sees what the internet sees:
#   scripts/smoke/port-scan.sh <public host or IP>
# It tries a TCP connection to each port and compares the result with what compose.prod.yaml and the security group
# should allow. Exit 0 when every port is as expected, 1 otherwise.
#
# Expected:  22 (SSH, your IP only), 80 (redirect to HTTPS), 443 (Nginx, HTTPS): open
#            8080 app (reached through Nginx only), 8081 actuator, 3000 Grafana, 5432 PostgreSQL, 6379 Redis,
#            9090 Prometheus: closed
# Port 22 counts as open only when you run this from the IP the security group allows.
#
# For a second opinion, if nmap is installed:  nmap -Pn -p 22,80,443,3000,5432,6379,8080,8081,9090 <host>
# On the host itself, every listener except 8080 and 22 must be on 127.0.0.1 (or not listed at all):
#   sudo ss -tlnp

set -uo pipefail

HOST="${1:?usage: scripts/smoke/port-scan.sh <host>}"

OPEN_PORTS=(22 80 443)
CLOSED_PORTS=(3000 5432 6379 8080 8081 9090)

is_open() {
    # bash's /dev/tcp opens a TCP connection; timeout stops a silently dropped SYN from hanging for minutes.
    timeout 3 bash -c "exec 3<>/dev/tcp/$HOST/$1" >/dev/null 2>&1
}

failures=0
printf '%-6s %-10s %-8s %s\n' PORT EXPECTED ACTUAL RESULT
for port in "${OPEN_PORTS[@]}" "${CLOSED_PORTS[@]}"; do
    expected=closed
    for p in "${OPEN_PORTS[@]}"; do [ "$p" = "$port" ] && expected=open; done
    if is_open "$port"; then actual=open; else actual=closed; fi
    if [ "$actual" = "$expected" ]; then result=ok; else result=WRONG; failures=$((failures + 1)); fi
    printf '%-6s %-10s %-8s %s\n' "$port" "$expected" "$actual" "$result"
done

if [ "$failures" -gt 0 ]; then
    echo "$failures port(s) not as expected" >&2
    exit 1
fi
echo "all ports as expected"
