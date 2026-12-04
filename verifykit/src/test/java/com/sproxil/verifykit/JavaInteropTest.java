package com.sproxil.verifykit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Proves the SDK is usable from plain Java, exactly as a Java app would call it. */
public class JavaInteropTest {
    private MockWebServer server;
    private VerifyKit verifyKit;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        verifyKit = new VerifyKit.Builder("test-key")
                .baseUrl(server.url("/").toString())
                .timeoutSeconds(10)
                .callbackExecutor(Runnable::run)
                .build();
    }

    @After
    public void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    public void callbackReceivesTheResult() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"successful\":true,\"message\":\"Authentic\",\"status\":\"GENUINE\"}"));
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<VerificationResult> received = new AtomicReference<>();
        AtomicReference<VerifyKitException> failure = new AtomicReference<>();

        Cancellable handle = verifyKit.verify("ABC123", new VerifyCallback() {
            @Override
            public void onSuccess(VerificationResult result) {
                received.set(result);
                done.countDown();
            }

            @Override
            public void onError(VerifyKitException error) {
                failure.set(error);
                done.countDown();
            }
        });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertNull(failure.get());
        assertEquals(VerificationStatus.GENUINE, received.get().getStatus());
        assertTrue(received.get().isGenuine());
        assertEquals("Authentic", received.get().getMessage());
        assertEquals(false, handle.isCancelled());
    }

    @Test
    public void callbackReceivesTypedErrors() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(403));
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<VerifyKitException> failure = new AtomicReference<>();

        verifyKit.verify("ABC123", new VerifyCallback() {
            @Override
            public void onSuccess(VerificationResult result) {
                done.countDown();
            }

            @Override
            public void onError(VerifyKitException error) {
                failure.set(error);
                done.countDown();
            }
        });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertTrue(failure.get() instanceof VerifyKitException.Unauthorized);
        assertEquals(403, ((VerifyKitException.Unauthorized) failure.get()).getHttpCode());
    }

    @Test
    public void blockingCallThrowsCheckedException() {
        server.enqueue(new MockResponse().setResponseCode(500));

        try {
            verifyKit.verifyBlocking("ABC123");
            throw new AssertionError("expected VerifyKitException");
        } catch (VerifyKitException e) {
            assertTrue(e instanceof VerifyKitException.Server);
        }
    }

    @Test
    public void staticFactoryIsCallable() {
        VerifyKit kit = VerifyKit.create("another-key");
        assertTrue(kit != null);
    }
}
