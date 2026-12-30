'use strict';

const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const source = readFileSync(join(__dirname, '..', 'spa.js'), 'utf8');
const handle = vm.runInNewContext(source + '\nhandler');

function check(method, uri, target) {
    const request = {
        method, uri,
        headers: { host: { value: 'qa.invalid' } },
        querystring: { code: { value: 'synthetic-code' } },
        cookies: { session: { value: 'synthetic-cookie' } }
    };
    const expected = { ...structuredClone(request), uri: target };
    assert.deepEqual(handle({ request }), expected, method + ' ' + uri);
}

const routes = ['/', '/access/invite', '/access/confirmed', '/access/callback'];

test('web navigation preserves the original query, cookies and headers', () => {
    for (const method of ['GET', 'HEAD']) {
        for (const route of routes) check(method, route, '/index.html');
    }
});

test('only GET and HEAD can select the web entry point', () => {
    for (const method of ['POST', 'PUT', 'DELETE', 'PATCH', 'OPTIONS']) {
        for (const route of routes) check(method, route, route);
    }
});

test('API, assets, association files, native callbacks and unknown paths pass through', () => {
    for (const method of ['GET', 'HEAD']) {
        for (const uri of [
            '/api', '/api/', '/api/v1/account', '/api/v1/studies', '/api/access/invite', '/apiary',
            '/assets', '/assets/chunk', '/assets/client.js', '/favicon.ico', '/robots.txt', '/index.html',
            '/.well-known', '/.well-known/apple-app-site-association', '/.well-known/assetlinks.json',
            '/access/android', '/access/windows', '/access/callback.js', '/access/callback/other',
            '/access%2Finvite', '/unknown'
        ]) check(method, uri, uri);
    }
});
