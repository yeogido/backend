import { check } from 'k6';
import exec from 'k6/execution';
import http from 'k6/http';
import { Counter, Gauge, Rate, Trend } from 'k6/metrics';
import { apiUrl } from '../config/env.js';
import { requestParams } from '../utils/headers.js';

const searchCase = __ENV.CASE || 'keyword';
if (!['keyword', 'natural', 'semantic', 'page', 'replay'].includes(searchCase)) {
  throw new Error(`Unknown CASE ${searchCase}`);
}

const pageSize = Number(__ENV.SIZE || 10);
const isFollowUp = searchCase === 'page' || searchCase === 'replay';
const keyword = searchCase === 'keyword'
  ? (__ENV.KEYWORD || '해안')
  : (__ENV.SEARCH_QUERY || '바다 산책을 즐기는 여행');
const expectedKeywords = (__ENV.EXPECTED_KEYWORDS ?? (searchCase === 'keyword' ? '' : '해안'))
  .split(',').map((term) => term.trim()).filter(Boolean);

const responseTime = new Trend('search_response_ms', true);
const requestCount = new Counter('search_requests');
const httpFailures = new Rate('search_http_failure');
const resultFailures = new Rate('search_result_failure');
const elapsedTime = new Gauge('search_elapsed_ms');

export const options = {
  vus: Number(__ENV.VUS || 1),
  duration: __ENV.DURATION || '15s',
  summaryTrendStats: ['count', 'min', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    search_http_failure: ['rate==0'],
    search_result_failure: ['rate==0'],
  },
};

function getCourses(cursor = {}, measured = false) {
  const query = { courseType: 'OFFICIAL', sort: 'LATEST', size: pageSize, keyword, ...cursor };
  const search = Object.entries(query)
    .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(value)}`)
    .join('&');
  const params = requestParams();
  if (measured) {
    params.headers['X-Perf-Measure'] = 'true';
  }
  if (measured && searchCase === 'replay') {
    params.headers['X-Perf-Recompute'] = 'true';
  }
  return http.get(apiUrl(`/api/v1/courses?${search}`), {
    ...params,
    timeout: '30s',
    redirects: 0,
    tags: { name: 'GET /api/v1/courses', search_case: searchCase, phase: measured ? 'measure' : 'setup' },
  });
}

function result(response) {
  if (response.status !== 200) return null;
  try {
    const body = response.json();
    return body.isSuccess ? body.result : null;
  } catch (_) {
    return null;
  }
}

function courseIds(page) {
  return Array.isArray(page?.items) ? page.items.map((item) => item?.courseId) : [];
}

function sameOrder(left, right) {
  return Array.isArray(left) && left.length === right.length && left.every((value, i) => value === right[i]);
}

function validPage(page) {
  const ids = courseIds(page);
  return ids.length === pageSize && ids.every((id) => Number.isSafeInteger(id) && id > 0)
    && new Set(ids).size === ids.length && page.cursorId === ids[ids.length - 1]
    && typeof page.hasNext === 'boolean' && sameOrder(page.extractedKeywords, expectedKeywords);
}

export function setup() {
  if (!isFollowUp) return {};

  const firstResponse = getCourses();
  const first = result(firstResponse);
  if (!validPage(first) || !first.hasNext || !first.cursorValue || !first.searchId) {
    throw new Error(`Could not prepare search cursor (HTTP ${firstResponse.status})`);
  }
  const cursor = { cursorId: first.cursorId, cursorValue: first.cursorValue };
  const secondResponse = getCourses(cursor);
  const second = result(secondResponse);
  const firstIds = new Set(courseIds(first));
  const expectedIds = courseIds(second);
  if (!validPage(second) || expectedIds.some((id) => firstIds.has(id))) {
    throw new Error(`Invalid second-page verification data (HTTP ${secondResponse.status})`);
  }
  if (__ENV.VERBOSE === 'true') {
    console.log(JSON.stringify({ firstIds: [...firstIds], secondIds: expectedIds, hasNext: second.hasNext }));
  }
  return { cursor, expectedIds, hasNext: second.hasNext };
}

export default function (data) {
  const response = getCourses(data.cursor, true);
  const page = result(response);
  const responseOk = response.status === 200;
  const resultOk = validPage(page)
    && (!isFollowUp || (sameOrder(courseIds(page), data.expectedIds) && page.hasNext === data.hasNext));
  check(response, { 'HTTP 200': () => responseOk, 'valid search page and ordered IDs': () => resultOk });
  responseTime.add(response.timings.duration);
  requestCount.add(1);
  httpFailures.add(!responseOk);
  resultFailures.add(!resultOk);
  elapsedTime.add(Date.now() - exec.scenario.startTime);
}

export function handleSummary({ metrics }) {
  const requests = metrics.search_requests?.values.count ?? 0;
  const measuredSeconds = (metrics.search_elapsed_ms?.values.max ?? 0) / 1000;
  const summary = {
    case: searchCase,
    vus: options.vus,
    configuredDuration: options.duration,
    measuredSeconds,
    requests,
    requestsPerSecond: measuredSeconds ? requests / measuredSeconds : null,
    httpFailureRate: metrics.search_http_failure?.values.rate ?? null,
    resultFailureRate: metrics.search_result_failure?.values.rate ?? null,
    responseMs: metrics.search_response_ms?.values ?? null,
  };
  const json = `${JSON.stringify(summary, null, 2)}\n`;
  return __ENV.OUTPUT ? { [__ENV.OUTPUT]: json, stdout: json } : { stdout: json };
}
