package cn.lan.huchuan;

import android.os.Looper;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=TextSendTest.TestApp.class)
public class TextSendTest {
    public static final class TestApp extends Transfers {
        final CountDownLatch started=new CountDownLatch(1),reply=new CountDownLatch(1);
        final List<String> posts=new ArrayList<>();
        volatile boolean fail;
        @Override void tick(){}
        @Override void poll(){}
        @Override String callControl(Lan target,String path,byte[] body)throws IOException {
            assertEquals("text",path);
            posts.add(new String(body,UTF_8));
            started.countDown();
            try{assertTrue(reply.await(10,TimeUnit.SECONDS));}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
            if(fail)throw new IOException("simulated failure");
            return null;
        }
    }
    private TestApp app;
    private Lan session()throws IOException {
        return new Lan("192.168.1.8",url->{throw new AssertionError("Unexpected network");});
    }
    @Before public void setup()throws Exception {
        app=(TestApp)RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings",0).edit().putBoolean("background",false).apply();
        app.session=session();
    }
    @After public void cleanup()throws Exception {
        app.reply.countDown();
        app.worker.shutdownNow();app.downloads.shutdownNow();app.outgoing.lane.shutdownNow();
        app.opener.shutdownNow();app.media.shutdown();
        assertTrue(app.media.awaitTermination(5,TimeUnit.SECONDS));
        app.database.close();
    }
    private void send(MainActivity ui)throws Exception {
        ui.draft.setText("原文");
        ui.sendText.performClick();
        assertTrue(app.started.await(5,TimeUnit.SECONDS));
    }
    private void finish()throws Exception {
        app.reply.countDown();
        app.worker.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void slowDoubleTapPostsOnceAndPreservesNewDraft()throws Exception {
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            send(ui);
            ui.sendText.performClick();
            ui.draft.setText("下一条");
            boolean locked=!ui.sendText.isEnabled();
            finish();
            assertEquals(Collections.singletonList("原文"),app.posts);
            assertTrue(locked);
            assertEquals("下一条",ui.draft.getText().toString());
            assertTrue(ui.sendText.isEnabled());
        }
    }
    @Test public void retypingSameContentStillCreatesANewDraft()throws Exception {
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            send(ui);
            ui.draft.setText("");
            ui.draft.setText("原文");
            finish();
            assertEquals("原文",ui.draft.getText().toString());
            assertTrue(ui.sendText.isEnabled());
        }
    }
    @Test public void unchangedDraftClearsAfterRecreationAndBackgroundCompletion()throws Exception {
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            send(ctl.get());
            ctl.recreate();
            MainActivity ui=ctl.get();
            assertFalse(ui.sendText.isEnabled());
            ctl.pause();
            finish();
            ctl.resume();
            assertEquals("",ui.draft.getText().toString());
            assertFalse(ui.sendText.isEnabled());
        }
    }
    @Test public void failedSendAllowsExplicitRetry()throws Exception {
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            app.fail=true;
            send(ui);
            finish();
            assertEquals("原文",ui.draft.getText().toString());
            assertTrue(ui.sendText.isEnabled());
            app.fail=false;
            ui.sendText.performClick();
            finish();
            assertEquals(Arrays.asList("原文","原文"),app.posts);
            assertEquals("",ui.draft.getText().toString());
        }
    }
    @Test public void replyFromOldConnectionCannotClearDraftOrBlockNextSend()throws Exception {
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            send(ui);
            app.session=session();
            finish();
            assertEquals("原文",ui.draft.getText().toString());
            assertTrue(ui.sendText.isEnabled());
        }
    }
}
