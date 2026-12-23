package cn.lan.huchuan;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Script control replies only. No screen or service is attached, so no discovery or download starts. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=ControlRecoveryTest.TestApp.class)
public class ControlRecoveryTest {
    private static final String ID="0123456789abcdef0123456789abcdef";
    private static final String SECOND="1123456789abcdef0123456789abcdef";
    private static final String FILES="{\"computer\":\"PC\",\"version\":\"abc\",\"files\":["+
        "{\"id\":\""+ID+"\",\"name\":\"one.txt\",\"size\":3},"+
        "{\"id\":\""+SECOND+"\",\"name\":\"two.txt\",\"size\":2}]}";

    public static final class TestApp extends Transfers {
        final List<String> calls=new ArrayList<>();
        IOException filesProblem,textProblem,ackProblem;
        String files=FILES,text;
        @Override String callControl(Lan target,String path,byte[] body) throws IOException {
            calls.add(path);
            if(path.startsWith("saved/")){
                if(ackProblem!=null)throw ackProblem;
                return null;
            }
            if(path.startsWith("files")){
                if(filesProblem!=null)throw filesProblem;
                return files;
            }
            if(path.startsWith("text?")){
                if(textProblem!=null)throw textProblem;
                return text;
            }
            throw new AssertionError(path);
        }
    }

    private TestApp app;
    private Lan target;

    @Before public void setUp() throws Exception {
        app=(TestApp)RuntimeEnvironment.getApplication();
        target=new Lan("192.168.1.8",url->{throw new AssertionError("Unexpected network request");});
        app.session=target;
        app.remembered=true;
        app.poll();
        assertEquals("files?known=abc",app.offers.query(target));
        app.files=null; // HTTP 204, including a pending file if the ACK was lost.
        app.calls.clear();
    }
    @After public void tearDown() throws Exception {
        app.worker.shutdownNow();
        app.downloads.shutdownNow();
        app.outgoing.lane.shutdownNow();
        app.media.shutdown();
        assertTrue(app.media.awaitTermination(5,TimeUnit.SECONDS));
        app.database.close();
    }
    private void connected(){
        assertSame(target,app.session);
        assertFalse(target.control.stopped());
        assertFalse(target.sending.stopped());
    }

    @Test public void independentFailuresKeepThePreviousCompleteSnapshots() throws Exception {
        app.text="[{\"id\":\"first\",\"fromPhone\":false,\"text\":\"hello\"}]";
        app.poll();
        assertEquals("first",app.known);
        app.text="[{\"id\":\"partial\",\"fromPhone\":false}]";
        app.poll();
        connected();
        assertEquals("first",app.known);
        assertEquals("hello",app.latestText);
        assertEquals("first",app.notes.getJSONObject(0).getString("id"));
        app.textProblem=new Lan.Status(503);
        app.poll();
        connected();
        app.textProblem=new SocketTimeoutException();
        app.poll();
        connected();
        app.textProblem=null;
        app.text="[{\"id\":\"second\",\"fromPhone\":false,\"text\":\"world\"}]";
        app.filesProblem=new SocketTimeoutException();
        app.poll();
        connected();
        assertEquals("second",app.known);
        assertEquals("world",app.latestText);
        assertEquals("files?known=abc",app.offers.query(target));
        assertEquals(ID,app.offers.next().id);
    }

    @Test public void ackRetriesBeforeTextEvenWhenListReturnsNoContent(){
        app.offers.saved.add(ID);
        app.ackProblem=new SocketTimeoutException();
        app.textProblem=new Lan.Status(503);
        app.poll();
        connected();
        assertEquals("saved/"+ID,app.calls.get(0));
        assertTrue(app.calls.contains("files?known=abc"));
        assertTrue(app.calls.contains("text?known="));
        assertTrue(app.offers.saved.contains(ID));
        assertEquals(SECOND,app.offers.next().id);
        app.calls.clear();
        app.ackProblem=null;
        app.poll();
        connected();
        assertEquals("saved/"+ID,app.calls.get(0));
        assertFalse(app.offers.saved.contains(ID));
        assertFalse(app.offers.pending.containsKey(ID));
        assertEquals(SECOND,app.offers.next().id);
    }

    @Test public void transientOutageNeedsConsecutiveIdleFailures(){
        app.filesProblem=app.textProblem=new SocketTimeoutException();
        app.poll();app.poll();connected();
        app.filesProblem=app.textProblem=null;
        app.poll();connected();
        app.filesProblem=app.textProblem=new SocketTimeoutException();
        app.poll();app.poll();connected();
        app.poll();
        assertNull(app.session);
        assertTrue(target.sending.stopped());
        assertTrue(target.control.stopped());
    }

    @Test public void activeUploadSurvivesRepeatedPollTimeoutsButNotExplicitDisconnect() throws Exception {
        HttpURLConnection ongoing=new HttpURLConnection(new URL(target.base)){
            public void connect(){}
            public void disconnect(){}
            public boolean usingProxy(){return false;}
        };
        target.sending.bind(ongoing,null);
        try{
            app.filesProblem=app.textProblem=new SocketTimeoutException();
            for(int i=0;i<4;i++)app.poll();
            connected();
            assertTrue(target.sending.active());
            app.filesProblem=null;
            app.textProblem=new Lan.Status(401);
            app.poll();
            assertNull(app.session);
            assertTrue(target.sending.stopped());
            assertTrue(target.control.stopped());
        } finally {target.sending.release();}
    }

    @Test public void expiredFileSessionStopsImmediately(){
        app.filesProblem=new Lan.Status(401);
        app.poll();
        assertNull(app.session);
        assertTrue(target.sending.stopped());
        assertTrue(target.control.stopped());
    }

    @Test public void deferredDownloadLetsOtherItemsProceedAndHasABoundedRetryBudget() throws Exception {
        RemoteOffers offers=app.offers;
        assertTrue(offers.defer(ID,100));
        offers.update(target,null);
        assertEquals(SECOND,offers.next(1599).id);
        assertEquals(ID,offers.next(5000).id);
        assertTrue(offers.defer(ID,5000));
        assertEquals(SECOND,offers.next(9499).id);
        assertEquals(ID,offers.next(20000).id);
        assertFalse(offers.defer(ID,20000));
        assertTrue(offers.failed.contains(ID));
        assertEquals(SECOND,offers.next(90000).id);
        offers.retryFailed();
        assertEquals(ID,offers.next(90000).id);
        assertTrue(offers.defer(ID,90000));
        offers.update(target,FILES);
        assertEquals(SECOND,offers.next(90001).id);
        assertTrue(Transfers.retryableDownload(new Lan.Status(409)));
        assertTrue(Transfers.retryableDownload(new Lan.Status(503)));
        assertTrue(Transfers.retryableDownload(new SocketTimeoutException()));
        assertFalse(Transfers.retryableDownload(new Lan.Status(401)));
        assertFalse(Transfers.retryableDownload(new Lan.Status(507)));
        assertFalse(Transfers.retryableDownload(new IOException()));
        assertFalse(Transfers.retryableDownload(new SecurityException()));
    }
}
