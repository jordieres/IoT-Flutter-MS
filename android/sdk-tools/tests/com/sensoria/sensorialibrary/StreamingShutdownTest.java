package com.sensoria.sensorialibrary;

/** Host JVM regression checks against the actual patched vendor JAR. */
public final class StreamingShutdownTest {
    private static class Command extends SACommand {
        Command() { super((Object) null); }
        @Override protected boolean isMyCharacteristic(SensoriaGattCharacteristic value) { return true; }
    }

    private static void require(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }

    private static Thread startRealReader(SASensoriaStreamingProtocols protocol) throws Exception {
        Thread reader = new Thread(protocol::readDataPoint);
        reader.setDaemon(true);
        reader.start();
        long deadline = System.nanoTime() + 1_000_000_000L;
        while (reader.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        require(reader.getState() == Thread.State.TIMED_WAITING, "SDK reader must wait for the next packet");
        return reader;
    }

    private static void testRealReader() throws Exception {
        // Unlike the isolated command test, this executes the real SDK's
        // readDataPoint() loop, including getLastError()'s destructive read.
        for (SASensoriaStreamingProtocols protocol : new SASensoriaStreamingProtocols[]{
                new SAF20Protocol(null, (short) 20), new SAJ20Protocol(null, (short) 20)}) {
            for (int i = 0; i < 3; i++) {
                Thread reader = startRealReader(protocol);
                protocol.stopRead();
                reader.join(1000);
                require(!reader.isAlive() && protocol.terminated, "Real SDK reader must acknowledge STOP");
            }
            Thread interruptedReader = startRealReader(protocol);
            interruptedReader.interrupt();
            interruptedReader.join(1000);
            require(!interruptedReader.isAlive() && protocol.terminated, "Real SDK reader must exit on interrupt");
        }
        System.out.println("PASS: real F20/J20 readers stop, restart and interrupt without losing the stop acknowledgement");
    }

    public static void main(String[] args) throws Exception {
        // Force JVM verification of every rewritten class without BLE hardware.
        for (String name : new String[]{"SACommand", "SAService", "SASensoriaStreamingProtocols",
                "SASensoriaStreamingService", "SASensoriaStreamingService$3", "CSBatteryService",
                "SASensoriaControlPointService"}) {
            Class.forName("com.sensoria.sensorialibrary." + name, false,
                    StreamingShutdownTest.class.getClassLoader());
        }
        System.out.println("PASS: patched classes load with JVM verification");
        Command missingReader = new Command();
        missingReader.stopped(); // stale acknowledgement from an earlier capture
        long started = System.nanoTime();
        try {
            missingReader.stopRead();
            throw new AssertionError("A stale acknowledgement must not report success");
        } catch (IllegalStateException expected) {
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            require(elapsed >= 1900 && elapsed < 4000, "Stop timeout must be bounded: " + elapsed + "ms");
            require(!missingReader.terminated, "Old acknowledgement must be cleared");
        }
        System.out.println("PASS: idle reader and stale acknowledgement time out");

        Command activeReader = new Command();
        for (int i = 0; i < 2; i++) {
            Thread reader = new Thread(() -> {
                activeReader.waitForCharacteristic(false);
                require(activeReader.getLastError() == SAErrors.ERROR_STOP, "STOP must reach active reader");
                activeReader.stopped();
            });
            reader.start();
            activeReader.stopRead();
            reader.join(1000);
            require(!reader.isAlive() && activeReader.terminated, "Reader must exit and acknowledge");
        }
        System.out.println("PASS: repeated live reader shutdown acknowledges and exits");
        testRealReader();
    }
}
