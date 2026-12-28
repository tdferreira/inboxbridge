#!/bin/sh
# Run inside the standard Compose database container. Its OpenSSL client can
# verify all three service names using the public CA, without publishing ports.
set -eu

handshake() {
  peer=$1
  port=$2
  shift 2
  # Compose starts the services before Quarkus is ready. Only retry a
  # refused connection, never a TLS handshake or certificate error.
  retries=30
  until report=$(timeout 15 openssl s_client -connect "$peer:$port" -servername "$peer" \
      -verify_hostname "$peer" -verify_return_error -CAfile /etc/inboxbridge/certs/ca.crt \
      -brief "$@" </dev/null 2>&1); do
    if [ "$retries" -gt 0 ] && printf '%s\n' "$report" | grep -q 'Connection refused'; then
      retries=$((retries - 1))
      sleep 1
      continue
    fi
    printf '%s\n' "$report" >&2
    exit 1
  done
  printf '%s\n' "$report" | grep -q 'Verification: OK'
  printf '%s\n' "$report" | grep -E 'Protocol version:|Negotiated TLS1.3 group:|Peer Temp Key:'
}

for peer in inboxbridge-admin inboxbridge; do
  echo "Checking $peer with default TLS preferences"
  handshake "$peer" 8443
  printf '%s\n' "$report" | grep -q 'Protocol version: TLSv1.3'
  printf '%s\n' "$report" | grep -q 'Negotiated TLS1.3 group: X25519MLKEM768'
  handshake "$peer" 8443 -tls1_3 -groups X25519MLKEM768
  printf '%s\n' "$report" | grep -q 'Negotiated TLS1.3 group: X25519MLKEM768'
  handshake "$peer" 8443 -tls1_3 -groups X25519
  printf '%s\n' "$report" | grep -Eq '(Peer Temp Key|Negotiated TLS1.3 group): X25519(,|$)'
done

# Request a classical first key share while advertising support for hybrid
# exchange. OpenSSL's server preference tiers should trigger a retry for ML-KEM.
handshake inboxbridge-admin 8443 -tls1_3 -groups X25519:X25519MLKEM768
printf '%s\n' "$report" | grep -q 'Negotiated TLS1.3 group: X25519MLKEM768'
handshake inboxbridge-admin 8443 -tls1_2 -groups prime256v1
printf '%s\n' "$report" | grep -q 'Protocol version: TLSv1.2'
echo 'Checking PostgreSQL TLS'
handshake postgres 5432 -starttls postgres
printf '%s\n' "$report" | grep -q 'Protocol version: TLSv1.3'
if [ "$PG_MAJOR" = 18 ]; then
  printf '%s\n' "$report" | grep -q 'Negotiated TLS1.3 group: X25519MLKEM768'
  handshake postgres 5432 -starttls postgres -tls1_3 -groups X25519:X25519MLKEM768
  printf '%s\n' "$report" | grep -q 'Negotiated TLS1.3 group: X25519MLKEM768'
  handshake postgres 5432 -starttls postgres -tls1_3 -groups X25519
  printf '%s\n' "$report" | grep -Eq '(Peer Temp Key|Negotiated TLS1.3 group): X25519(,|$)'
else
  printf '%s\n' "$report" | grep -Eq 'prime256v1|secp256r1'
fi

# Check the actual API response, including a forged request header. Use a fresh
# connection per offer and keep CA verification on even for the classical cases.
check_exchange() {
  expected=$1
  shift
  response=$(printf 'GET /api/health/summary HTTP/1.1\r\nHost: inboxbridge-admin\r\nX-InboxBridge-Key-Exchange: bogus\r\nConnection: close\r\n\r\n' |
    timeout 15 openssl s_client -connect inboxbridge-admin:8443 -servername inboxbridge-admin \
      -verify_hostname inboxbridge-admin -verify_return_error -CAfile /etc/inboxbridge/certs/ca.crt \
      -quiet "$@")
  actual=$(printf '%s\n' "$response" | tr -d '\r' | awk 'tolower($1) == "x-inboxbridge-key-exchange:" {print $2}')
  if [ "$actual" != "$expected" ]; then
    echo "Expected $expected key exchange header, got '$actual'" >&2
    exit 1
  fi
}
check_exchange hybrid -tls1_3 -groups X25519MLKEM768
check_exchange hybrid -tls1_3 -groups X25519:X25519MLKEM768
check_exchange classical -tls1_3 -groups X25519
check_exchange classical -tls1_2 -groups prime256v1 -cipher ECDHE-RSA-AES128-GCM-SHA256
