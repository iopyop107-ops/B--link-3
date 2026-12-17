import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.blink.app.capture.NativeVideoReceiver;
import org.blink.app.capture.NativeVideoTransport;

/** Exercises the receiver-side JNI callbacks and sender-side JNI transport in one host JVM. */
public final class JniReceiverHarness {
    static byte[] fixture(int size, int seed, int nalType) {
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) out[i] = (byte) ((i * 31 + seed) & 0xff);
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1; out[4] = (byte) nalType;
        return out;
    }
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String code = "a1b2c3d4e5f607182930";
        byte[] config = fixture(52, 4, 0x67);
        byte[] idr = fixture(8500, 8, 0x65);
        byte[] delta = fixture(2100, 12, 0x41);
        CountDownLatch gotUnits = new CountDownLatch(3);
        CountDownLatch gotAfterRotation = new CountDownLatch(1);
        CountDownLatch gotNewCodeSession = new CountDownLatch(1);
        CountDownLatch disconnected = new CountDownLatch(1);
        AtomicReference<byte[]> gotConfig = new AtomicReference<>();
        AtomicReference<byte[]> gotIdr = new AtomicReference<>();
        AtomicReference<byte[]> gotDelta = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();

        NativeVideoReceiver receiver = new NativeVideoReceiver(new NativeVideoReceiver.Listener() {
            @Override public void onState(String state) {
                if ("DISCONNECTED".equals(state)) disconnected.countDown();
            }
            @Override public void onVideoConfig(int width, int height, byte[] data) {
                if (width != 640 || height != 360) error.set("incorrect codec dimensions");
                gotConfig.set(data); gotUnits.countDown();
            }
            @Override public void onVideoFrame(long ptsUs, boolean keyFrame, byte[] data) {
                if (ptsUs == 33333L && keyFrame) gotIdr.set(data);
                else if (ptsUs == 66666L && !keyFrame) gotDelta.set(data);
                else if (ptsUs == 99999L && !keyFrame) gotAfterRotation.countDown();
                else if (ptsUs == 123456L && keyFrame) gotNewCodeSession.countDown();
                else error.set("incorrect frame metadata");
                gotUnits.countDown();
            }
        });
        long receiverHandle = receiver.nativeStartReceiver(port, code, receiver);
        if (receiverHandle == 0) throw new AssertionError("receiver did not start");
        NativeVideoTransport sender = new NativeVideoTransport();
        long senderHandle = 0;
        try {
            senderHandle = sender.nativeConnect("127.0.0.1", port, code);
            if (senderHandle == 0) throw new AssertionError("sender failed to pair");
            if (!sender.nativeSetFormat(senderHandle, 640, 360, config)) throw new AssertionError("config send failed");
            if (!sender.nativeSendFrame(senderHandle, idr, 33333L, true)) throw new AssertionError("IDR send failed");
            if (!sender.nativeSendFrame(senderHandle, delta, 66666L, false)) throw new AssertionError("delta send failed");
            if (!gotUnits.await(5, TimeUnit.SECONDS)) throw new AssertionError("receiver callback timed out");
            if (!Arrays.equals(config, gotConfig.get())) throw new AssertionError("codec config differs");
            if (!Arrays.equals(idr, gotIdr.get())) throw new AssertionError("IDR bytes differ");
            if (!Arrays.equals(delta, gotDelta.get())) throw new AssertionError("delta bytes differ");
            if (error.get() != null) throw new AssertionError(error.get());

            String rotatedCode = "0f1e2d3c4b5a69788796";
            if (!receiver.nativeRotatePairingCode(receiverHandle, rotatedCode))
                throw new AssertionError("native pairing-code rotation failed");
            if (!sender.nativeSendFrame(senderHandle, delta, 99999L, false))
                throw new AssertionError("existing session did not survive pairing-code rotation");
            if (!gotAfterRotation.await(3, TimeUnit.SECONDS))
                throw new AssertionError("existing encrypted session was interrupted by code rotation");

            boolean oldCodeRejected = false;
            try {
                long oldHandle = sender.nativeConnect("127.0.0.1", port, code);
                if (oldHandle != 0) sender.nativeClose(oldHandle);
            } catch (IllegalStateException expected) { oldCodeRejected = true; }
            if (!oldCodeRejected) throw new AssertionError("old pairing code was accepted after rotation");

            sender.nativeClose(senderHandle); senderHandle = 0;
            if (!disconnected.await(3, TimeUnit.SECONDS)) throw new AssertionError("authenticated close callback missing");
            long rotatedSender = sender.nativeConnect("127.0.0.1", port, rotatedCode);
            if (rotatedSender == 0) throw new AssertionError("new pairing code was not accepted");
            try {
                if (!sender.nativeSetFormat(rotatedSender, 640, 360, config))
                    throw new AssertionError("new-code codec config send failed");
                if (!sender.nativeSendFrame(rotatedSender, idr, 123456L, true))
                    throw new AssertionError("new-code IDR send failed");
                if (!gotNewCodeSession.await(3, TimeUnit.SECONDS))
                    throw new AssertionError("new pairing-code session produced no video callback");
            } finally { sender.nativeClose(rotatedSender); }
            long stopStart = System.nanoTime();
            receiver.nativeStopReceiver(receiverHandle);
            receiverHandle = 0;
            long stopMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart);
            if (stopMillis > 500) throw new AssertionError("receiver shutdown took too long: " + stopMillis + "ms");
            System.out.println("JNI_BIDIRECTIONAL_VIDEO_PASS config=52 idr=8500 delta=2100 rotation=preserves-session old-code=rejected new-code=accepted shutdown_ms=" + stopMillis);
        } finally {
            if (senderHandle != 0) sender.nativeClose(senderHandle);
            if (receiverHandle != 0) receiver.nativeStopReceiver(receiverHandle);
        }
    }
}
