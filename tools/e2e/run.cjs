const fs=require('fs'),crypto=require('crypto'),assert=require('assert'),path=require('path');
const runpy=(file,...args)=>require('child_process').execFileSync('python',[`tools/e2e/${file}.py`, fs.readFileSync('.qa/pid','utf-8').trim(),...args],{stdio:'inherit',timeout:18000});
async function main(){
    const {chromium}=require('playwright-core');
    const browser=await chromium.launch({executablePath:'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',headless:true,args:['--no-proxy-server','--disable-background-networking']});
    await runBrowserChecks(browser, exerciseTransfers);
}

async function runBrowserChecks(browser, exercise){
    const errors=[];
    try {
        const ctx=await browser.newContext({isMobile:true, hasTouch:true,viewport:{width:393,height:852},userAgent:'Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 Chrome/134.0.0.0 Mobile Safari/537.36',acceptDownloads:true});
        // Catch uncaught exceptions from every page, including during navigation and teardown.
        ctx.on('weberror',event=>errors.push(event.error()));
        await exercise(ctx);
    } catch(error) {
        errors.push(error);
    } finally {
        try { await browser.close(); } catch(error) { errors.push(error); }
    }
    if(errors.length===1) throw errors[0];
    if(errors.length) throw new AggregateError(errors,'Browser acceptance failed');
}

function verifyUploadedImages(inbox, images, readFile=fs.readFileSync){
    for(const {name,buffer} of images){
        const received=readFile(path.join(inbox,name));
        assert.ok(received.equals(buffer),`Uploaded image bytes differ: ${name}`);
    }
}

async function exerciseTransfers(ctx){
const page=await ctx.newPage();page.setDefaultTimeout(8000);
const url=fs.readFileSync('.qa/qr.test','utf-8').trim(); assert(url.startsWith('http://127.0.0.1:'));
await page.goto(url.split('#')[0]);await page.waitForSelector('#pin');await page.screenshot({path:'.qa/pair.png'});
await page.locator('#pin').evaluate(input=>{
    const clipboardData=new DataTransfer();
    clipboardData.setData('text/plain','123 456');
    input.dispatchEvent(new ClipboardEvent('paste',{clipboardData,cancelable:true}));
});
assert.strictEqual(await page.inputValue('#pin'),'123456');
assert(await page.locator('#peer').isHidden());
await page.goto('about:blank');await page.goto(url);await page.waitForSelector('#select');assert(!page.url().includes('#')); console.log('QR linked and address fragment removed');
assert(await page.locator('#peer').isVisible());
assert(await page.locator('#sendText').isDisabled());
for(const width of [320,393]){
    await page.setViewportSize({width,height:852});
    assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    assert((await page.locator('.receive').boundingBox()).y<(await page.locator('#draft').boundingBox()).y);
}
const phoneHome=await page.screenshot({path:'.qa/phone-home.png',fullPage:true});
const prompt='  中文 🚀\n\t<script>日志</script>  ';
await page.fill('#draft',prompt);await page.click('#sendText');await page.waitForSelector('#notes textarea');
assert.strictEqual(await page.inputValue('#notes textarea'),prompt);console.log('Text round trip OK');
assert(await page.locator('#sendText').isDisabled());
runpy('inline');
await page.waitForFunction(()=>document.querySelector('#notes textarea')?.value==='desktop inline 123');
console.log('Desktop inline text -> browser while file controls remain visible: OK');
await page.fill('#draft','快捷发送');
await page.locator('#draft').press('Control+Enter');
await page.waitForFunction(()=>document.querySelector('#notes textarea')?.value==='快捷发送');
assert.strictEqual(await page.inputValue('#draft'),'');
const seed=crypto.randomBytes(1024*1024*4+138);
fs.writeFileSync('.qa/desktop-QA.bin',seed);
if(process.env.HC_USE_IPC) require('child_process').execFileSync(process.argv[2]+'/HuChuan.exe',['--local-test',require('path').resolve('.qa/desktop-QA.bin')],{timeout:15000});
else runpy('pick');
await page.waitForSelector('a.save');const [download]=await Promise.all([page.waitForEvent('download'),page.locator('a.save').click()]);
assert.strictEqual(download.suggestedFilename(),'desktop-QA.bin');assert.deepStrictEqual(fs.readFileSync(await download.path()),seed);console.log('desktop->mobile browser exact bytes',seed.length);
// Exercise the browser's real conditional refresh, not just the HTTP handler.
const stable = page.waitForResponse(r => {
    const u = new URL(r.url());
    return u.pathname === '/api/files' && !!u.searchParams.get('known') && r.status() === 204;
});
await page.click('#refresh');
await stable;
assert.strictEqual(await page.locator('a.save').count(),1);
console.log('Unchanged file list retained on HTTP 204');
const phoneName='手机 测试 # 01.bin';
const logo=fs.readFileSync('src/Assets/logo.png');
// Use distinct PNGs so a mix-up between filenames is observable.
const images=[
    {name:'截图 A.png',mimeType:'image/png',buffer:phoneHome},
    {name:'截图 B.png',mimeType:'image/png',buffer:logo}
];
await page.locator('#file').setInputFiles([{name:phoneName,mimeType:'application/octet-stream',buffer:seed},{name:phoneName,mimeType:'application/octet-stream',buffer:Buffer.from('sample')},{name:'空白.txt',mimeType:'text/plain',buffer:Buffer.alloc(0)},...images]);
await page.waitForFunction(()=>document.querySelectorAll('#uploads .good').length===5);
assert.strictEqual(await page.textContent('#uploadCount'),'5');
const inbox=process.argv[2]+'/test-inbox/';
assert.deepStrictEqual(fs.readFileSync(inbox+phoneName),seed);assert.strictEqual(fs.readFileSync(inbox+'手机 测试 # 01 (1).bin','utf8'),'sample');assert.strictEqual(fs.statSync(inbox+'空白.txt').size,0);
verifyUploadedImages(inbox, images);
console.log('mobile browser->desktop exact bytes, duplicate, empty and images: OK');
await page.screenshot({path:'.qa/mobile.png',fullPage:true});runpy('screen');
if(process.env.HC_DRAG_TEST){runpy('drag',inbox);await page.waitForTimeout(1700);assert.strictEqual(await page.locator('a.save').count(),1);}
// In this isolated loopback instance, store the bytes but drop the first response.
// A manual retry should GET the original receipt rather than upload another copy.
const lostName='lost-response.txt', lostBody=Buffer.from('one completed transfer');
let uploadCount=0, savedStatus=0, operation;
const countPosts = request => {
    if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/upload') uploadCount++;
};
page.on('request', countPosts);
await page.route('**/api/upload', async route => {
    operation=route.request().headers()['x-transfer-id'];
    const response=await route.fetch();
    savedStatus=response.status();
    await response.dispose();
    await route.abort('failed');
}, {times:1});
await page.locator('#file').setInputFiles({name:lostName,mimeType:'text/plain',buffer:lostBody});
const retry=page.locator('#uploads button').filter({hasText:'重试'});
await retry.waitFor();
assert.strictEqual(savedStatus,200);
assert.ok(operation);
const [receipt]=await Promise.all([
    page.waitForResponse(r => new URL(r.url()).pathname === '/api/upload/'+operation),
    retry.click()
]);
assert.strictEqual(receipt.status(),200);
await page.locator('#uploads li').filter({hasText:lostName}).locator('.good').waitFor();
page.off('request',countPosts);
assert.strictEqual(uploadCount,1);
assert.deepStrictEqual(fs.readFileSync(inbox+lostName),lostBody);
assert.deepStrictEqual(fs.readdirSync(inbox).filter(n=>n.startsWith('lost-response')), [lostName]);
console.log('Lost upload response recovered without resending bytes');
// Hold a normal transfer while one independent text refresh fails.
const duringName='during-refresh.txt', duringBody=Buffer.from('independent lanes');
// Delay the first XHR at the browser boundary. Avoid holding a Playwright
// route open across another request (it can serialize unrelated routes).
await page.evaluate(()=>{
    const send=XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.send=function(body){
        XMLHttpRequest.prototype.send=send;
        window.resumeTestUpload=()=>send.call(this,body);
    };
});
// Keep the outage in place until observed. A background poll can precede the
// manual refresh, especially while the desktop UI test has Node blocked.
const textPoll=/\/api\/text\?known=/;
const outage=route=>route.fulfill({status:503});
await page.route(textPoll,outage);
try {
    await page.locator('#file').setInputFiles({name:duringName,mimeType:'text/plain',buffer:duringBody});
    await page.waitForFunction(()=>!!window.resumeTestUpload);
    assert((await page.locator('#uploads li').first().textContent()).includes(duringName));
    await page.click('#refresh');
    await page.locator('#textStatus').filter({hasText:'文字同步暂时中断'}).waitFor();
    assert.strictEqual(await page.textContent('#status'),'已连接');
    assert.strictEqual(await page.locator('a.save').count(),1);
} finally {
    await page.unroute(textPoll,outage);
    await page.evaluate(()=>{ window.resumeTestUpload?.(); delete window.resumeTestUpload; });
}
await page.locator('#uploads li').filter({hasText:duringName}).locator('.good').waitFor();
assert.deepStrictEqual(fs.readFileSync(inbox+duringName),duringBody);
await page.click('#refresh');
await page.waitForFunction(()=>!document.querySelector('#textStatus').textContent.includes('文字同步暂时中断'));
console.log('A temporary text sync failure neither cancels an upload nor clears the file list');

// Simulate a legacy computer with no receipt endpoint. A retry must never
// infer permission to send the bytes again from an absent receipt.
const legacyName='legacy.txt', legacyBody=Buffer.from('confirm before resend');
const legacy=page.locator('#uploads li').filter({hasText:legacyName});
const legacyRetry=legacy.getByRole('button',{name:'重试'});
const posts=[];
page.on('request',request=>{
    if (request.method()==='POST' && new URL(request.url()).pathname==='/api/upload')
        posts.push(request.headers()['x-transfer-id']);
});
await page.route('**/api/upload',route=>route.abort('failed'),{times:1});
await page.locator('#file').setInputFiles({name:legacyName,mimeType:'text/plain',buffer:legacyBody});
await legacy.locator('.error').filter({hasText:'结果未确认'}).waitFor();
assert.strictEqual(posts.length,1);
assert.ok(posts[0]);
const query='**/api/upload/'+posts[0];
await page.route(query,route=>route.fulfill({status:409}),{times:1});
await legacyRetry.click();
await legacy.locator('.error').filter({hasText:'仍在处理'}).waitFor();
assert.strictEqual(posts.length,1);
await page.route(query,route=>route.fulfill({status:404}),{times:2});
async function chooseResend(accept) {
    const dialog=page.waitForEvent('dialog').then(async d=>{
        const message=d.message();
        if (accept) await d.accept(); else await d.dismiss();
        assert.strictEqual(d.type(),'confirm');
        assert.ok(message.includes(legacyName) && message.includes('重复文件'));
    });
    await Promise.all([dialog,legacyRetry.click()]);
}
await chooseResend(false);
await legacy.locator('.error').filter({hasText:'结果未确认'}).waitFor();
assert.strictEqual(posts.length,1);
assert.ok(!fs.existsSync(inbox+legacyName));
await chooseResend(true);
await legacy.locator('.good').waitFor();
assert.deepStrictEqual(posts,[posts[0],posts[0]]);
assert.deepStrictEqual(fs.readFileSync(inbox+legacyName),legacyBody);
console.log('Pending receipt and legacy lookup require a decision before resend');
await page.locator('#leave').click();await page.waitForSelector('#pin');runpy('screen','NewCode');
await page.fill('#pin',fs.readFileSync('.qa/pin.test','utf-8').trim());await page.click('#connect');await page.waitForSelector('#select');assert.strictEqual(await page.locator('a.save').count(),0);console.log('manual PIN reconnect and list eviction OK');
await page.reload(); await page.waitForSelector('#select');console.log('normal page reload OK');
await page.locator('#leave').click();await page.waitForSelector('#pin');
await page.route('**/api/pair',route=>route.fulfill({status:204}),{times:1});
await page.route('**/api/files',route=>route.fulfill({status:503}),{times:1});
await page.fill('#pin','123456');await page.click('#connect');
await page.locator('#error').filter({hasText:'电脑已受理配对'}).waitFor();
assert(await page.locator('#connect').isEnabled() && await page.locator('#transfer').isHidden());
console.log('Pairing accepted but list unavailable: clear recovery message');
}

module.exports={runBrowserChecks,verifyUploadedImages};
if(require.main===module) main().catch(e=>{console.error(e);process.exitCode=1});
