import {describe, expect, it, vi} from 'vitest';
import {
    AttachmentApi,
    formatSize,
    MAX_ATTACHMENT_BYTES,
    parseUploaded,
    refusal,
} from '../chat-ui/src/app/chat/attachments.ts';
import {AttachmentTray} from '../chat-ui/src/app/chat/AttachmentTray.ts';
import {canAttach, Composer} from '../chat-ui/src/app/chat/Composer.ts';
import {ChatActions, postJson} from '../chat-ui/src/app/chat/actions.ts';
import {HttpError} from '../chat-ui/src/app/http.ts';

const flush = () => new Promise(resolve => setTimeout(resolve, 0));
const file = (name, size = 3) => new File([new Uint8Array(size)], name);
const uploaded = (name, id = 'id-' + name) => ({id, name, image: name.endsWith('.png')});
const NO_COMMANDS = {list: () => Promise.resolve([])};

/** An uploader whose uploads finish when the test says. */
function manualUploader() {
    const pending = [];
    return {
        pending,
        upload: vi.fn(f => new Promise((resolve, reject) => pending.push({file: f, resolve, reject}))),
    };
}

describe('attachment helpers', () => {
    it('reads an upload and refuses a malformed one', () => {
        expect(parseUploaded({id: 'a', name: 'b.png', image: true})).toEqual({id: 'a', name: 'b.png', image: true});
        expect(() => parseUploaded({id: 'a', name: 'b'})).toThrow(/Malformed attachment/);
    });

    it('refuses empty files and files over the limit before uploading', () => {
        expect(refusal({size: 0})).toBe('Empty file');
        expect(refusal({size: MAX_ATTACHMENT_BYTES + 1})).toMatch(/Over 10 MB/);
        expect(refusal({size: MAX_ATTACHMENT_BYTES})).toBeNull();
    });

    it('writes sizes for people', () => {
        expect(formatSize(820)).toBe('820 B');
        expect(formatSize(14_200)).toBe('14 kB');
        expect(formatSize(3_240_000)).toBe('3.2 MB');
    });

    it('uploads the bytes under the file name and reads the reply', async () => {
        const fetch = vi.fn(async () => new Response(JSON.stringify(uploaded('my shot.png')), {status: 201}));
        const api = new AttachmentApi({fetch, onUnauthorized: vi.fn()});
        const result = await api.upload(file('my shot.png'));
        expect(fetch.mock.calls[0][0]).toBe('/api/v1/chat/attachments?name=my%20shot.png');
        expect(fetch.mock.calls[0][1].method).toBe('POST');
        expect(result.name).toBe('my shot.png');
    });

    it('rejects with the reason the IDE gave', async () => {
        const fetch = async () => new Response(JSON.stringify({error: 'Files over 10 MB cannot be attached'}), {status: 413});
        const error = await new AttachmentApi({fetch, onUnauthorized: vi.fn()}).upload(file('a.bin')).catch(e => e);
        expect(error).toBeInstanceOf(HttpError);
        expect(error.status).toBe(413);
        expect(error.reason).toBe('Files over 10 MB cannot be attached');
    });

    it('postJson carries the IDE reason too, and copes without one', async () => {
        const gone = async () => new Response(JSON.stringify({error: 'Attach it again.'}), {status: 410});
        await expect(postJson('/prompt', {}, gone)).rejects.toMatchObject({status: 410, reason: 'Attach it again.'});
        const bare = async () => new Response('', {status: 500});
        await expect(postJson('/stop', {}, bare)).rejects.toMatchObject({status: 500, reason: null});
    });
});

describe('AttachmentTray', () => {
    it('shows each picked file uploading, then ready, and gives the ids in picking order', async () => {
        const uploader = manualUploader();
        const tray = new AttachmentTray(uploader);
        tray.add([file('a.png'), file('b.txt')]);
        expect(tray.element.hidden).toBe(false);
        expect(tray.ids()).toBeNull();
        expect(tray.problem()).toMatch(/Wait/);
        expect(tray.element.textContent).toContain('Uploading…');
        uploader.pending[1].resolve(uploaded('b.txt'));
        uploader.pending[0].resolve(uploaded('a.png'));
        await flush();
        expect(tray.ids()).toEqual(['id-a.png', 'id-b.txt']);
        expect(tray.problem()).toBeNull();
        expect(tray.element.children[0].textContent).toContain('Image, 3 B');
    });

    it('keeps a failed file with the reason until it is removed', async () => {
        const uploader = manualUploader();
        const tray = new AttachmentTray(uploader);
        const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        tray.add([file('a.bin')]);
        uploader.pending[0].reject(new HttpError('/x', 413, 'Too big for the IDE'));
        await flush();
        warn.mockRestore();
        expect(tray.element.textContent).toContain('Too big for the IDE');
        expect(tray.ids()).toBeNull();
        expect(tray.problem()).toMatch(/Remove/);
        tray.element.querySelector('.attachment-remove').click();
        expect(tray.ids()).toEqual([]);
        expect(tray.element.hidden).toBe(true);
    });

    it('does not upload a file it refuses', () => {
        const uploader = manualUploader();
        const tray = new AttachmentTray(uploader);
        tray.add([file('empty.txt', 0)]);
        expect(uploader.upload).not.toHaveBeenCalled();
        expect(tray.element.textContent).toContain('Empty file');
    });

    it('names each remove button after its file', () => {
        const tray = new AttachmentTray(manualUploader());
        tray.add([file('notes.md')]);
        expect(tray.element.querySelector('.attachment-remove').getAttribute('aria-label')).toBe('Remove notes.md');
    });

    it('ignores an upload that finishes after its file was removed', async () => {
        const uploader = manualUploader();
        const tray = new AttachmentTray(uploader);
        tray.add([file('a.png')]);
        tray.element.querySelector('.attachment-remove').click();
        uploader.pending[0].resolve(uploaded('a.png'));
        await flush();
        expect(tray.element.children).toHaveLength(0);
        expect(tray.ids()).toEqual([]);
    });

    it('hides the button and the chips while files cannot be sent, keeping them', () => {
        const tray = new AttachmentTray(manualUploader());
        tray.add([file('a.png')]);
        tray.setAvailable(false);
        expect(tray.button.hidden).toBe(true);
        expect(tray.element.hidden).toBe(true);
        tray.setAvailable(true);
        expect(tray.element.hidden).toBe(false);
    });
});

describe('Composer with attachments', () => {
    function setUp(post = vi.fn(() => Promise.resolve())) {
        const uploader = manualUploader();
        const composer = new Composer(new ChatActions(post), NO_COMMANDS, uploader);
        document.body.replaceChildren(composer.element);
        composer.update({running: false, questionOpen: false});
        const input = composer.element.querySelector('textarea');
        const tray = composer.element.querySelector('.attachment-list');
        const pick = files => {
            const picker = composer.element.querySelector('input[type=file]');
            Object.defineProperty(picker, 'files', {value: files, configurable: true});
            picker.dispatchEvent(new Event('change'));
        };
        const send = async text => {
            input.value = text;
            composer.element.dispatchEvent(new Event('submit', {cancelable: true}));
            await flush();
        };
        return {composer, post, uploader, input, tray, pick, send};
    }

    it('offers attaching only with a new prompt', () => {
        expect(canAttach({running: false, questionOpen: false})).toBe(true);
        expect(canAttach({running: true, questionOpen: false})).toBe(false);
        expect(canAttach({running: false, questionOpen: true})).toBe(false);
    });

    it('sends the uploads with the prompt and then lets them go', async () => {
        const {post, uploader, tray, pick, send} = setUp();
        pick([file('a.png')]);
        uploader.pending[0].resolve(uploaded('a.png'));
        await flush();
        await send('look at this');
        expect(post).toHaveBeenCalledWith('/prompt', {text: 'look at this', attachments: ['id-a.png']});
        expect(tray.children).toHaveLength(0);
    });

    it('does not send while an upload is still running, and says why', async () => {
        const {composer, post, pick, send} = setUp();
        pick([file('a.png')]);
        await send('look');
        expect(post).not.toHaveBeenCalled();
        expect(composer.element.querySelector('.form-error').textContent).toMatch(/Wait for the attachments/);
    });

    it('steers without the attachments, which wait for the next prompt', async () => {
        const {composer, post, uploader, tray, pick, send} = setUp();
        pick([file('a.png')]);
        uploader.pending[0].resolve(uploaded('a.png'));
        await flush();
        composer.update({running: true, questionOpen: false});
        await send('faster');
        expect(post).toHaveBeenCalledWith('/nudge', {text: 'faster'});
        expect(tray.children).toHaveLength(1);
    });

    it('drops attachments the IDE no longer has and shows its explanation', async () => {
        const post = vi.fn(() => Promise.reject(new HttpError('/prompt', 410, 'Attach it again.')));
        const {composer, uploader, tray, input, pick, send} = setUp(post);
        pick([file('a.png')]);
        uploader.pending[0].resolve(uploaded('a.png'));
        await flush();
        const error = vi.spyOn(console, 'error').mockImplementation(() => undefined);
        await send('look');
        error.mockRestore();
        expect(tray.children).toHaveLength(0);
        expect(input.value).toBe('look');
        expect(composer.element.querySelector('.form-error').textContent).toBe('Attach it again.');
    });
});
