#!/usr/bin/env bash
# Configura login social (Google e/ou GitHub) no Keycloak local via Identity Brokering.
# Uso:
#   GOOGLE_CLIENT_ID=... GOOGLE_CLIENT_SECRET=... ./scripts/configure-social-login.sh
#   GITHUB_CLIENT_ID=... GITHUB_CLIENT_SECRET=... ./scripts/configure-social-login.sh
# As credenciais são pedidas ao provedor (Google Cloud Console / GitHub OAuth Apps) e NUNCA
# devem ser commitadas. Em produção, faça o mesmo via IaC/Admin API com segredos gerenciados.
set -euo pipefail

REALM="${KEYCLOAK_REALM:-orders}"
CONTAINER="${KEYCLOAK_CONTAINER:-orders-keycloak}"
KCADM="/opt/keycloak/bin/kcadm.sh"

echo "Autenticando no Keycloak (admin local)..."
docker exec "$CONTAINER" "$KCADM" config credentials \
  --server http://localhost:8080 --realm master --user "${KEYCLOAK_ADMIN:-admin}" --password "${KEYCLOAK_ADMIN_PASSWORD:-admin}" >/dev/null

upsert_provider() {
  local alias="$1" provider_id="$2" client_id="$3" client_secret="$4"
  local config
  config=$(printf '{"clientId":"%s","clientSecret":"%s","defaultScope":"openid profile email"}' "$client_id" "$client_secret")
  if docker exec "$CONTAINER" "$KCADM" get "identity-provider/instances/$alias" -r "$REALM" >/dev/null 2>&1; then
    docker exec "$CONTAINER" "$KCADM" update "identity-provider/instances/$alias" -r "$REALM" \
      -s "enabled=true" -s "providerId=$provider_id" -s "config=$config" >/dev/null
    echo "Provedor '$alias' atualizado."
  else
    docker exec "$CONTAINER" "$KCADM" create identity-provider/instances -r "$REALM" \
      -s "alias=$alias" -s "providerId=$provider_id" -s "enabled=true" -s "config=$config" >/dev/null
    echo "Provedor '$alias' criado."
  fi
}

if [[ -n "${GOOGLE_CLIENT_ID:-}" && -n "${GOOGLE_CLIENT_SECRET:-}" ]]; then
  upsert_provider "google" "google" "$GOOGLE_CLIENT_ID" "$GOOGLE_CLIENT_SECRET"
  echo "Callback Google : http://localhost:8081/realms/$REALM/broker/google/endpoint"
else
  echo "Google ignorado (defina GOOGLE_CLIENT_ID e GOOGLE_CLIENT_SECRET)."
fi

if [[ -n "${GITHUB_CLIENT_ID:-}" && -n "${GITHUB_CLIENT_SECRET:-}" ]]; then
  upsert_provider "github" "github" "$GITHUB_CLIENT_ID" "$GITHUB_CLIENT_SECRET"
  echo "Callback GitHub : http://localhost:8081/realms/$REALM/broker/github/endpoint"
else
  echo "GitHub ignorado (defina GITHUB_CLIENT_ID e GITHUB_CLIENT_SECRET)."
fi

echo "Pronto. Acesse http://localhost:8081/realms/$REALM/account ou o login do realm para testar."
