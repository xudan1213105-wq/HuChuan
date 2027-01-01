const test = require('node:test');
const assert = require('node:assert/strict');
const { EventEmitter } = require('node:events');
const path = require('node:path');
const { runBrowserChecks, verifyUploadedImages } = require('./run.cjs');

function fakeBrowser(onClose = () => {}) {
    const context = new EventEmitter();
    return { newContext: async () => context, close: async () => onClose(context) };
}

test('expected network errors and console messages do not fail acceptance', async () => {
    await runBrowserChecks(fakeBrowser(), async ctx => {
        ctx.emit('requestfailed', { url: () => 'http://127.0.0.1/api/upload' });
        ctx.emit('console', { type: () => 'error' });
    });
});

test('an uncaught browser exception fails an otherwise successful run after cleanup', async () => {
    let closed = false;
    const browser = fakeBrowser(() => { closed = true; });
    await assert.rejects(runBrowserChecks(browser, async ctx => {
        ctx.emit('weberror', { error: () => new Error('uncaught') });
    }), /uncaught/);
    assert.ok(closed);
});

test('an exception while closing the browser also fails acceptance', async () => {
    const browser = fakeBrowser(ctx => ctx.emit('weberror', { error: () => new Error('late') }));
    await assert.rejects(runBrowserChecks(browser, async () => {}), /late/);
});

test('browser exceptions retain the original test and cleanup failures', async () => {
    const errors = ['uncaught', 'test', 'close'].map(message => new Error(message));
    const browser = fakeBrowser(() => { throw errors[2]; });
    await assert.rejects(runBrowserChecks(browser, async ctx => {
        ctx.emit('weberror', { error: () => errors[0] });
        throw errors[1];
    }), error => {
        assert.ok(error instanceof AggregateError);
        assert.deepEqual(error.errors, errors);
        return true;
    });
});

const images = ['截图 A.png', '截图 B.png'].map((name, index) => ({
    name, buffer: Buffer.from([0x89, 0x50, 0x4e, 0x47, index])
}));
const [a, b] = images.map(image => Buffer.from(image.buffer));
function verify(first, second) {
    const files = new Map([
        [path.join('inbox', '截图 A.png'), first],
        [path.join('inbox', '截图 B.png'), second]
    ]);
    verifyUploadedImages('inbox', images, filename => {
        const bytes = files.get(filename);
        if (!bytes) throw new Error('ENOENT: ' + filename);
        return bytes;
    });
}

test('images match their own filenames and bytes', () => verify(a, b));
test('swapped images fail', () => assert.throws(() => verify(b, a), /bytes differ: 截图 A\.png/));
test('missing image fails', () => assert.throws(() => verify(a, undefined), /ENOENT: .*截图 B\.png/));
test('truncated image fails', () => assert.throws(() => verify(a.subarray(0, 3), b), /bytes differ: 截图 A\.png/));
test('same-length corruption of the second image fails', () =>
    assert.throws(() => verify(a, a), /bytes differ: 截图 B\.png/));
