import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Spool } from '../src/spool.js';
import { Session } from '../src/session.js';
import { startMirror } from '../src/mirror.js';
import { loadConfig } from '../src/config.js';

const logger = { warn() {}, error() {}, info() {}, debug() {}, child() { return this; } };
const OWN = '212600000001@s.whatsapp.net';
const NOW = Math.floor(Date.now() / 1000);

/** A linked session without a socket, in a bot whose mirror takes the own chat of `selfChats`. */
function linked({ selfChats = ['clinic'], sent = [] } = {}) {
    const spool = new Spool(':memory:');
    const mirror = startMirror({
        spool, file: ':memory:', url: 'http://orthoflow/hook', secret: 'm'.repeat(32),
        sessionIds: ['clinic'], selfChatSessionIds: selfChats, logger, batchSize: 50,
    });
    const session = Object.create(Session.prototype);
    Object.assign(session, {
        id: 'clinic', spool, logger, state: 'open',
        auth: { creds: { me: { id: '212600000001:7@s.whatsapp.net', lid: '99887766:7@lid' } } },
        config: { simulateTyping: false, guardNewChatsPerDay: 0 },
        guard: { tryAcquire: () => ({ ok: true }) },
        sock: {
            onWhatsApp: async jid => [{ exists: true, jid }],
            sendMessage: async (jid, content, { messageId }) => { sent.push([jid, content.text]); return { key: { id: messageId } }; },
        },
    });
    return { session, spool, mirror: mirror.spool };
}

const text = (body, over = {}) => ({
    key: { id: 'M1', remoteJid: OWN, fromMe: true, ...over.key }, messageTimestamp: NOW,
    message: over.message ?? { conversation: body },
});

test('what the owner writes to their own number goes to the mirror and never to the CRM', async () => {
    const { session, spool, mirror } = linked();
    await session.forward(text('karima bnani tnin jay m3a 5 dl 3chiya'), 'live');

    const [event] = mirror.due(10);
    assert.equal(event.type, 'self.message');
    assert.equal(event.data.body, 'karima bnani tnin jay m3a 5 dl 3chiya');
    assert.equal(event.data.phoneE164, '+212600000001');
    assert.equal(event.data.occurredAt, new Date(NOW * 1000).toISOString());
    assert.equal(spool.due(10).length, 0, 'nothing for the CRM');
});

test('the own chat is recognised under its hidden id, and a quoted answer keeps what it quotes', async () => {
    const { session, mirror } = linked();
    await session.forward(text('', {
        key: { remoteJid: '99887766@lid' },
        message: { extendedTextMessage: { text: 'oui', contextInfo: { stanzaId: 'Q1' } } },
    }), 'offline');
    assert.deepEqual(mirror.due(10).map(e => [e.data.body, e.data.quotedWamid]), [['oui', 'Q1']]);
});

test('a session that is not named keeps its own chat to itself', async () => {
    const { session, spool, mirror } = linked({ selfChats: [] });
    await session.forward(text('karima lundi 17h'), 'live');
    assert.equal(mirror.due(10).length + spool.due(10).length, 0);
});

test('forwarded texts, media, history and messages from anyone else are not requests', async () => {
    const { session, mirror } = linked();
    await session.forward(text('', { message: { extendedTextMessage: { text: 'lundi 17h', contextInfo: { isForwarded: true, forwardingScore: 1 } } } }), 'live');
    await session.forward(text('', { message: { audioMessage: { ptt: true } } }), 'live');
    await session.forward(text('lundi 17h'), 'history');
    await session.forward(text('lundi 17h', { key: { fromMe: false } }), 'live');
    await session.forward({ ...text('lundi 17h'), messageTimestamp: undefined }, 'live');
    assert.equal(mirror.due(10).length, 0);
});

test('a patient chat is still an ordinary message, for the CRM and the mirror', async () => {
    const { session, spool, mirror } = linked();
    await session.forward(text('lundi 17h', { key: { remoteJid: '212611111111@s.whatsapp.net', fromMe: false } }), 'live');
    assert.deepEqual(spool.due(10).map(e => e.type), ['message.upsert']);
    assert.deepEqual(mirror.due(10).map(e => e.type), ['message.upsert']);
});

test('answering in the own chat is not opening a new chat', async () => {
    const sent = [];
    const { session, spool } = linked({ sent });
    await session.sendText({ messageId: 'reply0001', to: '212600000001', text: 'Répondez OUI' });
    assert.deepEqual(sent, [[OWN, 'Répondez OUI']]);
    assert.equal(spool.isOwnSend('reply0001'), true, 'its echo will be recognised as ours');
    assert.equal(spool.chatsOpenedSince('clinic', 0).n, 0);
    await assert.rejects(session.sendText({ messageId: 'reply0002', to: '212622222222', text: 'Bonjour' }), { code: 'NEW_CHAT_GUARD' });
});

test('only a mirrored session may be named', () => {
    const base = { API_KEY: 'k'.repeat(32), WEBHOOK_SECRET: 's'.repeat(32), WEBHOOK_URL: 'http://app:8080/hook' };
    assert.ok(loadConfig({ ...base, MIRROR_SELF_CHAT_SESSION_IDS: 'a' }).problems.length);
    const mirrored = { ...base, MIRROR_WEBHOOK_URL: 'http://o:8080/h', MIRROR_WEBHOOK_SECRET: 'm'.repeat(32), MIRROR_SESSION_IDS: 'a' };
    assert.deepEqual(loadConfig({ ...mirrored, MIRROR_SELF_CHAT_SESSION_IDS: 'a' }).problems, []);
    assert.ok(loadConfig({ ...mirrored, MIRROR_SELF_CHAT_SESSION_IDS: 'b' }).problems.length);
});
