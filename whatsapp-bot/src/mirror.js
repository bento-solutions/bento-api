import { Spool } from './spool.js';
import { WebhookDeliverer } from './webhook.js';

/**
 * Copies the events of some sessions to a second receiver. The copy has its own spool and its own
 * deliverer, so each receiver acknowledges, retries and falls behind on its own: an outage of one
 * never delays or loses the other's events. The main spool is untouched.
 *
 * For the sessions in `selfChatSessionIds` it also gets what the owner writes in the number's chat
 * with itself, as `self.message` events. Those exist only here: they are never put in the main spool.
 */
export function startMirror({ spool, file, url, secret, sessionIds, selfChatSessionIds = [], logger, batchSize }) {
    const sessions = new Set(sessionIds);
    const copy = new Spool(file);
    spool.onEnqueue = (sessionId, type, data, now) => {
        if (sessions.has(sessionId)) copy.enqueue(sessionId, type, data, now);
    };
    const selfChats = new Set(selfChatSessionIds);
    spool.onSelfMessage = (sessionId, data) => {
        if (sessions.has(sessionId) && selfChats.has(sessionId)) copy.enqueue(sessionId, 'self.message', data);
    };
    const deliverer = new WebhookDeliverer({ url, secret, spool: copy, logger, batchSize });
    return { spool: copy, deliverer };
}
