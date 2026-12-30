// Teste de carga (k6) para o cenário de disputa por estoque.
//
// Pré-requisitos:
//   - aplicação rodando (perfil dev/own-auth ou OIDC com um token de admin)
//   - k6 instalado (https://k6.io/docs/get-started/installation/)
//
// Exemplo (perfil own-auth; obtenha o cookie via /api/auth/login e exporte):
//   K6_COOKIE="orders_session=<token>" k6 run load/order-burst.js
//
// O script cria um produto com estoque igual a STOCK e dispara ITERATIONS pedidos de 1 unidade
// em paralelo. O critério de sucesso é: nenhum pedido confirmado além do estoque e nenhum
// estoque negativo (verificação manual via API/relatórios). Acompanhe as métricas de Outbox,
// pagamentos e logs durante a execução.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const COOKIE = __ENV.K6_COOKIE || '';
const BEARER = __ENV.K6_BEARER || '';
const STOCK = Number(__ENV.STOCK || 20);
const ITERATIONS = Number(__ENV.ITERATIONS || 60);

const createdOrders = new Counter('orders_created');
const failedOrders = new Counter('orders_failed');

export const options = {
  scenarios: {
    order_burst: {
      executor: 'shared-iterations',
      vus: Number(__ENV.VUS || 20),
      iterations: ITERATIONS,
      maxDuration: '2m',
    },
  },
};

function authHeaders(extra = {}) {
  const headers = { 'Content-Type': 'application/json', ...extra };
  if (COOKIE) {
    headers['Cookie'] = COOKIE;
  } else if (BEARER) {
    headers['Authorization'] = `Bearer ${BEARER}`;
  }
  return headers;
}

export function setup() {
  const suffix = Math.random().toString(36).slice(2, 8);
  const payload = JSON.stringify({
    name: `Carga k6 ${suffix}`,
    category: 'carga',
    price: 10.0,
    initialStock: STOCK,
  });
  const response = http.post(`${BASE_URL}/api/products`, payload, { headers: authHeaders() });
  check(response, { 'produto criado (201)': (r) => r.status === 201 });
  if (response.status !== 201) {
    throw new Error(`Falha ao criar produto: ${response.status} ${response.body}`);
  }
  return { productId: JSON.parse(response.body).id };
}

export default function (data) {
  const body = JSON.stringify({
    region: 'LAB',
    items: [{ productId: data.productId, quantity: 1 }],
  });
  const response = http.post(`${BASE_URL}/api/orders`, body, { headers: authHeaders() });
  if (response.status === 201) {
    createdOrders.add(1);
  } else {
    failedOrders.add(1);
  }
  check(response, { 'pedido aceito (201) ou rejeitado por estoque (409)': (r) => r.status === 201 || r.status === 409 });
  sleep(0.1);
}

// Depois da execução, aguarde o processamento assíncrono e verifique:
//   GET /api/reports/top-products?...  -> quantidade vendida <= STOCK
//   GET /api/products/<id>/stock      -> quantity >= 0, reservedQuantity = 0, availableQuantity >= 0
//   GET /api/orders?status=CONFIRMED  -> no máximo STOCK pedidos para o produto
