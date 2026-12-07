#!/usr/bin/env bash
# Runs one wallet payment through the compose stack (docker compose --profile stack up -d) under one sampled trace,
# then asks Jaeger for that trace and checks it spans tender, settle and Kafka: tender's request and its call to
# settle, settle's request and its Kafka send, and tender consuming settle's event.
# Usage: scripts/trace-check.sh [tender-url] [settle-url] [jaeger-url]
set -euo pipefail

tender=${1:-http://localhost:8081}
settle=${2:-http://localhost:8080}
jaeger=${3:-http://localhost:16686}
operator='Authorization: Bearer tk_demooperator_demo-operator-secret'

wait_for() {
  for _ in $(seq 1 90); do
    curl -fs "$1" >/dev/null && return
    sleep 2
  done
  echo "$1 never became ready" >&2
  exit 1
}
wait_for "$tender/actuator/health"
wait_for "$settle/actuator/health/readiness"
wait_for "$jaeger/"

json='Content-Type: application/json'
merchant=$(curl -fs -H "$operator" -H "$json" -d '{"name":"shop","currency":"USD"}' "$tender/api/v1/merchants")
merchant_key="Authorization: Bearer $(jq -r .apiKey <<<"$merchant")"
customer=$(curl -fs -H "$operator" -H "$json" -d '{"name":"alice","currency":"USD"}' "$tender/api/v1/customers")

# Fund the customer's wallet from outside tender, as a bank would, with settle's demo admin client.
token=$(curl -fs -u demo-admin:demo-admin-secret -d grant_type=client_credentials \
  -d 'scope=accounts:write transfers:write admin' "$settle/oauth2/token" | jq -r .access_token)
bank=$(curl -fs -H "Authorization: Bearer $token" -H "$json" \
  -d '{"name":"bank","currency":"USD","kind":"SYSTEM"}' "$settle/api/v1/accounts" | jq -r .id)
curl -fs -o /dev/null -H "Authorization: Bearer $token" -H "$json" -H "Idempotency-Key: fund-$(date +%s)-$RANDOM" \
  -d "{\"sourceAccountId\":\"$bank\",\"destinationAccountId\":\"$(jq -r .settleAccountId <<<"$customer")\",\"amount\":10000,\"currency\":\"USD\"}" \
  "$settle/api/v1/transfers"

trace=$(openssl rand -hex 16)
traced() { echo "traceparent: 00-$trace-$(openssl rand -hex 8)-01"; }

payment=$(curl -fs -H "$merchant_key" -H "$json" -H "$(traced)" -H "Idempotency-Key: $(openssl rand -hex 8)" \
  -d "{\"customerId\":\"$(jq -r .id <<<"$customer")\",\"amount\":2500,\"currency\":\"USD\"}" "$tender/api/v1/payments")
id=$(jq -r .id <<<"$payment")
[ "$(jq -r .status <<<"$payment")" = AUTHORIZED ] || { echo "authorise failed: $payment" >&2; exit 1; }
captured=$(curl -fs -H "$merchant_key" -H "$json" -H "$(traced)" -H "Idempotency-Key: $(openssl rand -hex 8)" \
  -d '{}' "$tender/api/v1/payments/$id/capture" | jq -r .status)
[ "$captured" = CAPTURED ] || { echo "capture failed: $captured" >&2; exit 1; }
echo "payment $id authorised and captured in trace $trace"

# Spans are exported in batches; wait until the trace holds every hop.
summary=''
for _ in $(seq 1 30); do
  summary=$(curl -fs "$jaeger/api/traces/$trace" | jq -r '
    .data[0] as $t | [$t.spans[] | ($t.processes[.processID].serviceName) + " "
      + ((.tags[] | select(.key == "span.kind") | .value) // "internal")] | unique | join(", ")' 2>/dev/null || true)
  if grep -q 'tender server' <<<"$summary" && grep -q 'tender client' <<<"$summary" &&
     grep -q 'settle server' <<<"$summary" && grep -q 'settle producer' <<<"$summary" &&
     grep -q 'tender consumer' <<<"$summary"; then
    echo "trace $trace: $summary"
    echo "view it at $jaeger/trace/$trace"
    exit 0
  fi
  sleep 2
done
echo "trace $trace is missing a hop; it has: ${summary:-nothing}" >&2
exit 1
