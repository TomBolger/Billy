/**
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Optional: the AdaptiveInfo watchface. With its connector link in settings, Billy can see what the
// face shows, put things on it, remember things for it, and pass on requests to change it to the
// face's own assistant (which applies them the next time the face's phone side syncs, within minutes
// while the face is on the watch). Only one watch app's phone side runs at a time, so everything goes
// through the face's relay, an MCP server at the link. Without a link these tools are not offered.

var config = require('../config');

var TIMEOUT_MS = 15000;

function schema(properties, required) {
    return {
        type: 'object',
        properties: properties,
        required: required || []
    };
}

function link() {
    var url = String(config.getSetting('ADAPTIVEINFO_URL', '') || '').replace(/\s+/g, '');
    return /^https:\/\/[^\s/]+\/mcp\/[a-f0-9]{24}\.[a-f0-9]{36}\/?$/.test(url) ? url : '';
}

exports.enabled = function() {
    return !!link();
};

exports.getDeclarations = function() {
    return [
        {
            type: 'function',
            name: 'watchface_screen',
            description: 'What the AdaptiveInfo watchface shows right now: its cards and, if allowed, roughly where the user is and what they are doing.',
            parameters: schema({}, [])
        },
        {
            type: 'function',
            name: 'watchface_change',
            description: 'Ask the AdaptiveInfo watchface to change itself, as if the user said it in the watchface settings: which kinds of cards to show more or less, card sizes and pins, look, battery, places. Applied within minutes, when the watchface is back on the watch. Pass the user\'s words.',
            parameters: schema({
                request: {type: 'string', description: 'What the user wants changed, in their words.'}
            }, ['request'])
        },
        {
            type: 'function',
            name: 'watchface_replies',
            description: 'The watchface assistant\'s answers to earlier change requests from the last day.',
            parameters: schema({}, [])
        },
        {
            type: 'function',
            name: 'watchface_add_card',
            description: 'Put something on the AdaptiveInfo watchface as a card, until a given time (a reminder of an errand, a pickup, something to bring). Only things the user asked for.',
            parameters: schema({
                title: {type: 'string', description: 'Short title, max 60 characters.'},
                detail: {type: 'string', description: 'What to show, max 200 characters.'},
                until: {type: 'string', description: 'ISO 8601 time after which it no longer matters. Default: 12 hours from now.'},
                importance: {type: 'integer', description: '1 nice to know ... 5 must not miss. Default 3.'}
            }, ['title'])
        },
        {
            type: 'function',
            name: 'watchface_remember',
            description: 'Remember a lasting fact about the user for the AdaptiveInfo watchface (it changes what the face shows), only when the user asks.',
            parameters: schema({
                text: {type: 'string', description: 'The fact, max 300 characters.'}
            }, ['text'])
        }
    ];
};

exports.shouldExpose = function(prompt) {
    return exports.enabled() && /\b(watch\s?face|face|adaptive\s?info|cards?|on my (watch|screen)|my screen)\b/i.test(prompt || '');
};

var seq = 0;
function call(tool, args, callback) {
    var url = link();
    if (!url) {
        callback({error: 'Add the AdaptiveInfo connector link in Billy\'s settings first.'});
        return;
    }
    var req = new XMLHttpRequest(), done = false;
    function finish(result) {
        if (done) return;
        done = true;
        callback(result);
    }
    req.open('POST', url, true);
    req.setRequestHeader('Content-Type', 'application/json');
    req.setRequestHeader('Accept', 'application/json');
    req.setRequestHeader('X-Collector', 'Billy');
    req.timeout = TIMEOUT_MS;
    req.onload = function() {
        var body = null;
        try { body = JSON.parse(req.responseText); } catch (e) {}
        if (req.status === 404) return finish({error: 'The AdaptiveInfo link no longer works: make a new one in the watchface settings and paste it into Billy\'s settings.'});
        if (!body || body.error) return finish({error: (body && body.error && body.error.message) || ('AdaptiveInfo relay error ' + req.status)});
        var r = body.result || {};
        if (/Unknown tool/.test(JSON.stringify(body))) return finish({error: 'The AdaptiveInfo relay is older than this Billy: it can\'t take change requests yet.'});
        var data = r.structuredContent;
        if (!data) {
            try { data = JSON.parse(((r.content || [])[0] || {}).text || '{}'); } catch (e) { data = {}; }
        }
        if (r.isError) return finish({error: data.error || (data.errors && data.errors[0]) || 'The watchface refused that.'});
        finish(data);
    };
    req.onerror = function() { finish({error: 'No connection to the AdaptiveInfo relay.'}); };
    req.ontimeout = function() { finish({error: 'The AdaptiveInfo relay did not answer.'}); };
    req.send(JSON.stringify({jsonrpc: '2.0', id: ++seq, method: 'tools/call', params: {name: tool, arguments: args || {}}}));
}

function slug(text) {
    return String(text || '').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').substring(0, 40) || 'note';
}

function normalizeArguments(call) {
    var args = call.arguments || {};
    if (typeof args === 'string') {
        try { return JSON.parse(args); } catch (e) { return {}; }
    }
    return args;
}

// Returns true when the call is one of these tools (the result comes through callback).
exports.execute = function(session, fn, callback) {
    var args = normalizeArguments(fn);
    switch (fn.name) {
    case 'watchface_screen':
        session.handleMessage({data: 'fLooking at your watchface'});
        call('get_screen', {}, callback);
        return true;
    case 'watchface_change':
        session.handleMessage({data: 'fAsking your watchface'});
        call('ask_watchface', {request: String(args.request || '').substring(0, 500)}, function(r) {
            if (!r.error) r.summary = 'Passed on. The watchface makes the change the next time it syncs, within minutes while it is on the watch.';
            callback(r);
        });
        return true;
    case 'watchface_replies':
        call('get_watchface_replies', {}, callback);
        return true;
    case 'watchface_add_card':
        session.handleMessage({data: 'fAdding to your watchface'});
        var until = args.until || new Date(Date.now() + 12 * 3600000).toISOString();
        call('upsert_items', {items: [{
            about: 'billy:' + slug(args.title),
            title: String(args.title || '').substring(0, 60),
            detail: String(args.detail || '').substring(0, 200),
            until: until,
            importance: Math.max(1, Math.min(5, parseInt(args.importance, 10) || 3)),
            source: 'Billy'
        }]}, callback);
        return true;
    case 'watchface_remember':
        call('remember', {text: String(args.text || '').substring(0, 300)}, callback);
        return true;
    default:
        return false;
    }
};
