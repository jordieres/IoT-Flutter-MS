import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import jdk.internal.org.objectweb.asm.*;
import jdk.internal.org.objectweb.asm.tree.*;
import static jdk.internal.org.objectweb.asm.Opcodes.*;

/** Incremental fix for the already-patched Sensoria 22.04a Android archive.
 * Run with JDK 17 (add exports for ASM and ASM tree), input and output JAR paths.
 * The original compatibility patch remains intact. */
class PatchSensoriaStreamingLifecycle {
    private static final String P = "com/sensoria/sensorialibrary/";
    private static final String COMMAND = P + "SACommand";
    private static final String STREAM = P + "SASensoriaStreamingService";
    private static final String BASE = P + "SAStreamingService";
    private static final String SERVICE = P + "SAService";
    private static final String PROTOCOL = "L" + P + "SASensoriaStreamingProtocols;";
    private static final String THREAD = "Ljava/lang/Thread;";
    private static final String WORKER = STREAM + "$MyWorkerThread";

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected input and output JAR paths");
        Path output = Path.of(args[1]);
        Files.copy(Path.of(args[0]), output);
        try (var zip = FileSystems.newFileSystem(output, Map.of())) {
            for (String name : new String[]{COMMAND, STREAM, SERVICE, STREAM + "$3", P + "SASensoriaStreamingProtocols", P + "CSBatteryService", P + "SASensoriaControlPointService"}) {
                Path file = zip.getPath("/" + name + ".class");
                ClassNode cls = new ClassNode(ASM8);
                new ClassReader(Files.readAllBytes(file)).accept(cls, 0);
                if (name.equals(COMMAND)) {
                    FieldNode flag = cls.fields.stream().filter(f -> f.name.equals("terminated") && f.desc.equals("Z")).findFirst().orElseThrow();
                    if ((flag.access & ACC_VOLATILE) != 0) throw new IllegalStateException("Already patched");
                    flag.access |= ACC_VOLATILE;
                    replaceStopRead(method(cls, "stopRead"));
                } else if (name.equals(STREAM)) {
                    // Initialization is written by the SDK worker and polled by another thread.
                    cls.fields.stream().filter(f -> f.name.equals("initialized")).findFirst().orElseThrow().access |= ACC_VOLATILE;
                    replacePause(method(cls, "pause"));
                    boundResume(method(cls, "resume"));
                    stopWorker(method(cls, "stop"));
                } else if (name.equals(SERVICE)) {
                    cls.fields.stream().filter(f -> f.name.equals("mServiceReady")).findFirst().orElseThrow().access |= ACC_VOLATILE;
                    allowClose(method(cls, "stop"));
                } else if (name.equals(STREAM + "$3")) {
                    // The receiving thread can also wait for BLE readiness.
                    // A timed-out pause interrupts it, so do not swallow that interrupt.
                    stopWaitingReceiver(method(cls, "run"));
                } else if (name.equals(P + "SASensoriaStreamingProtocols")) {
                    stopInterruptedReader(method(cls, "readDataPoint"));
                } else {
                    bindCallbackHandlerToMainLooper(cls);
                }
                ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                    @Override protected String getCommonSuperClass(String a, String b) {
                        if (a.equals(b)) return a;
                        try { return super.getCommonSuperClass(a, b); }
                        catch (LinkageError | RuntimeException e) { return "java/lang/Object"; }
                    }
                };
                cls.accept(writer);
                Files.write(file, writer.toByteArray());
            }
        } catch (Exception e) {
            Files.deleteIfExists(output);
            throw e;
        }
        System.out.println("Sensoria streaming lifecycle patch applied");
    }

    private static MethodNode method(ClassNode cls, String name) {
        return cls.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals("()V")).findFirst().orElseThrow();
    }

    private static void reset(MethodNode m) {
        m.instructions.clear(); m.tryCatchBlocks.clear(); m.localVariables = null;
        m.visibleLocalVariableAnnotations = null; m.invisibleLocalVariableAnnotations = null;
    }

    private static void fail(MethodVisitor m, String message) {
        m.visitTypeInsn(NEW, "java/lang/IllegalStateException"); m.visitInsn(DUP);
        m.visitLdcInsn(message);
        m.visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
        m.visitInsn(ATHROW);
    }

    private static void replaceStopRead(MethodNode m) {
        reset(m);
        Label loop = new Label(), done = new Label(), sleep = new Label();
        // Request stop at the tail of the command's unbounded queue. Only the
        // confirmed live receiver calls this method; no stale STOP for idle links.
        // The reused command can retain true from the previous capture. Clear
        // that old acknowledgement before asking the current reader to stop.
        m.visitVarInsn(ALOAD, 0); m.visitInsn(ICONST_0); m.visitFieldInsn(PUTFIELD, COMMAND, "terminated", "Z");
        m.visitVarInsn(ALOAD, 0); m.visitTypeInsn(NEW, P + "StopObject"); m.visitInsn(DUP);
        m.visitMethodInsn(INVOKESPECIAL, P + "StopObject", "<init>", "()V", false);
        m.visitMethodInsn(INVOKEVIRTUAL, COMMAND, "setCharacteristic", "(L" + P + "QueueableComplexObject;)V", false);
        m.visitMethodInsn(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false); m.visitVarInsn(LSTORE, 1);
        m.visitLabel(loop); m.visitVarInsn(ALOAD, 0); m.visitFieldInsn(GETFIELD, COMMAND, "terminated", "Z");
        m.visitJumpInsn(IFNE, done);
        m.visitMethodInsn(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false); m.visitVarInsn(LLOAD, 1);
        m.visitInsn(LSUB); m.visitLdcInsn(2_000_000_000L); m.visitInsn(LCMP); m.visitJumpInsn(IFLT, sleep);
        fail(m, "Sensoria streaming reader did not terminate within 2 seconds");
        m.visitLabel(sleep); m.visitInsn(LCONST_1);
        m.visitMethodInsn(INVOKESTATIC, "java/lang/Thread", "sleep", "(J)V", false); m.visitJumpInsn(GOTO, loop);
        m.visitLabel(done); m.visitInsn(RETURN);
    }

    private static void basePause(MethodVisitor m) {
        m.visitVarInsn(ALOAD, 0); m.visitMethodInsn(INVOKESPECIAL, BASE, "pause", "()V", false);
        m.visitVarInsn(ALOAD, 0); m.visitInsn(ACONST_NULL); m.visitFieldInsn(PUTFIELD, STREAM, "receiveThread", THREAD);
    }

    private static void replacePause(MethodNode m) {
        reset(m);
        Label cleanup = new Label(), begin = new Label(), end = new Label(), handler = new Label();
        m.visitTryCatchBlock(begin, end, handler, "java/lang/Throwable");
        m.visitVarInsn(ALOAD, 0); m.visitFieldInsn(GETFIELD, STREAM, "receiveThread", THREAD); m.visitVarInsn(ASTORE, 1);
        m.visitVarInsn(ALOAD, 1); m.visitJumpInsn(IFNULL, cleanup);
        m.visitVarInsn(ALOAD, 1); m.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Thread", "isAlive", "()Z", false); m.visitJumpInsn(IFEQ, cleanup);
        m.visitVarInsn(ALOAD, 0); m.visitFieldInsn(GETFIELD, STREAM, "command", PROTOCOL); m.visitJumpInsn(IFNULL, cleanup);
        m.visitLabel(begin); m.visitVarInsn(ALOAD, 0); m.visitFieldInsn(GETFIELD, STREAM, "command", PROTOCOL);
        m.visitMethodInsn(INVOKEVIRTUAL, P + "SASensoriaStreamingProtocols", "stopRead", "()V", false);
        // Acknowledge and join: a resumed capture must never overlap the old reader.
        m.visitVarInsn(ALOAD, 1); m.visitLdcInsn(500L);
        m.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Thread", "join", "(J)V", false);
        Label joined = new Label();
        m.visitVarInsn(ALOAD, 1); m.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Thread", "isAlive", "()Z", false);
        m.visitJumpInsn(IFEQ, joined); fail(m, "Sensoria reader did not exit after stop acknowledgement");
        m.visitLabel(joined);
        m.visitLabel(end); m.visitJumpInsn(GOTO, cleanup);
        m.visitLabel(handler); m.visitVarInsn(ASTORE, 2);
        m.visitVarInsn(ALOAD, 1); m.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Thread", "interrupt", "()V", false);
        basePause(m); m.visitVarInsn(ALOAD, 2); m.visitInsn(ATHROW);
        m.visitLabel(cleanup); basePause(m); m.visitInsn(RETURN);
    }

    private static void boundResume(MethodNode m) {
        int clock = m.maxLocals;
        InsnList first = new InsnList();
        first.add(new MethodInsnNode(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false));
        first.add(new VarInsnNode(LSTORE, clock));
        m.instructions.insert(first);
        FieldInsnNode field = null;
        for (AbstractInsnNode n : m.instructions.toArray()) if (n instanceof FieldInsnNode f && f.getOpcode() == GETFIELD && f.name.equals("initialized")) { field = f; break; }
        if (field == null || !(field.getPrevious() instanceof VarInsnNode)) throw new IllegalStateException("Unexpected resume layout");
        MethodNode check = new MethodNode(); Label ok = new Label();
        check.visitMethodInsn(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
        check.visitVarInsn(LLOAD, clock); check.visitInsn(LSUB); check.visitLdcInsn(10_000_000_000L); check.visitInsn(LCMP); check.visitJumpInsn(IFLT, ok);
        fail(check, "Sensoria streaming initialization timed out"); check.visitLabel(ok);
        m.instructions.insertBefore(field.getPrevious(), check.instructions);
    }

    private static void stopWorker(MethodNode m) {
        MethodNode x = new MethodNode(); Label done = new Label();
        x.visitVarInsn(ALOAD, 0); x.visitFieldInsn(GETFIELD, STREAM, "mWorkerThread", "L" + WORKER + ";"); x.visitVarInsn(ASTORE, 1);
        x.visitVarInsn(ALOAD, 1); x.visitJumpInsn(IFNULL, done);
        x.visitVarInsn(ALOAD, 1); x.visitMethodInsn(INVOKEVIRTUAL, WORKER, "quit", "()Z", false); x.visitInsn(POP);
        // Leave the field intact: the receiving worker may concurrently read it
        // to quit the same looper. quit() is idempotent and the service is discarded.
        x.visitLabel(done); m.instructions.insert(x.instructions);
    }

    private static void bindCallbackHandlerToMainLooper(ClassNode cls) {
        // These vendor services used new Handler() and previously started on
        // the UI thread. Preserve that callback looper when started off-thread.
        for (MethodNode m : cls.methods) {
            if (!m.name.equals("start")) continue;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n instanceof MethodInsnNode call && call.owner.equals("android/os/Handler")
                        && call.name.equals("<init>") && call.desc.equals("()V")) {
                    m.instructions.insertBefore(call, new MethodInsnNode(INVOKESTATIC,
                            "android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", false));
                    call.desc = "(Landroid/os/Looper;)V";
                    return;
                }
            }
        }
        throw new IllegalStateException("Expected implicit Handler constructor in " + cls.name);
    }

    private static void allowClose(MethodNode m) {
        // The first IFEQ branches to ERROR_GATT_NOT_PAUSED. Fall through to
        // the existing GATT close path even if pause could not finish normally.
        for (AbstractInsnNode n : m.instructions.toArray()) {
            if (n instanceof JumpInsnNode j && j.getOpcode() == IFEQ) {
                m.instructions.insertBefore(j, new InsnNode(POP));
                m.instructions.remove(j); return;
            }
        }
        throw new IllegalStateException("Unexpected service stop layout");
    }

    private static void stopInterruptedReader(MethodNode m) {
        // SACommand translates an interrupted queue poll into a null read and
        // ERROR_INTERRUPTED_EXCEPTION. The streaming loop must exit on that
        // result, not keep polling forever after its GATT is closed.
        for (AbstractInsnNode n : m.instructions.toArray()) {
            if (n instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC
                    && field.name.equals("ERROR_STOP") && n.getNext() instanceof JumpInsnNode jump
                    && jump.getOpcode() == IF_ACMPNE) {
                // getLastError() CONSUMES the error. Compare the same value
                // against both terminal states; a second read would lose STOP.
                LabelNode stopped = new LabelNode();
                LabelNode checkStop = new LabelNode();
                m.instructions.insert(jump, stopped);
                InsnList check = new InsnList();
                check.add(new InsnNode(DUP));
                check.add(new FieldInsnNode(GETSTATIC, P + "SAErrors", "ERROR_INTERRUPTED_EXCEPTION",
                        "L" + P + "SAErrors;"));
                check.add(new JumpInsnNode(IF_ACMPNE, checkStop));
                check.add(new InsnNode(POP));
                check.add(new JumpInsnNode(GOTO, stopped));
                check.add(checkStop);
                m.instructions.insertBefore(n, check);
                return;
            }
        }
        throw new IllegalStateException("Expected streaming stop comparison");
    }

    private static void stopWaitingReceiver(MethodNode m) {
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            if ("java/lang/InterruptedException".equals(t.type)) {
                // The catch entry has the exception on the stack; return instead
                // of looping forever waiting for a service that is shutting down.
                InsnList x = new InsnList(); x.add(new InsnNode(POP)); x.add(new InsnNode(RETURN));
                m.instructions.insert(t.handler, x); return;
            }
        }
        throw new IllegalStateException("Unexpected receiver layout");
    }
}
