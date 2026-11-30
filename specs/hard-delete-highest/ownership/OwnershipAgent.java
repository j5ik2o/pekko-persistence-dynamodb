package ownership;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassVisitor;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import jdk.internal.org.objectweb.asm.Opcodes;

/** Per-fork observations from the pinned SDK builders. No network redirects or replacement clients. */
public final class OwnershipAgent {
    public static final class Resource {
        public final String kind;
        public final Object instance;
        public final boolean ordinary;
        public int closes;

        Resource(String kind, Object instance, boolean ordinary) {
            this.kind = kind;
            this.instance = instance;
            this.ordinary = ordinary;
        }
    }

    /** Suspends one already admitted operation before the private transport checks or acquires its SDK. */
    public static final class AdmissionGate {
        private final CountDownLatch arrived = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        public boolean awaitArrival() throws InterruptedException {
            return arrived.await(30, TimeUnit.SECONDS);
        }

        public void release() {
            resume.countDown();
        }
    }

    private static volatile AdmissionGate admissionGate;

    public static AdmissionGate armAdmission() {
        AdmissionGate gate = new AdmissionGate();
        admissionGate = gate;
        return gate;
    }

    public static void beforeAcquire() throws InterruptedException {
        AdmissionGate gate = admissionGate;
        if (gate != null) {
            gate.arrived.countDown();
            if (!gate.resume.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("ownership probe timed out before releasing the admitted operation");
            }
        }
    }

    private static final String SELF = "ownership/OwnershipAgent";
    private static final List<Resource> resources = new ArrayList<>();
    public static volatile java.util.function.Consumer<Object> onSorted;
    public static volatile java.util.function.Consumer<Object> onPayload;

    public static void normalized(Object map) {
        java.util.function.Consumer<Object> callback = onSorted;
        if (callback != null) callback.accept(map);
    }

    public static void payload(Object value) {
        java.util.function.Consumer<Object> callback = onPayload;
        if (callback != null) callback.accept(value);
    }

    public static final AtomicLong keyWork = new AtomicLong();
    public static final AtomicLong componentWork = new AtomicLong();
    public static volatile boolean countComponents;
    public static volatile boolean failPrivateBuild;
    public static volatile boolean failPrivateClose;
    public static int closeFaults;
    public static boolean installed;

    public static synchronized void reset() {
        AdmissionGate gate = admissionGate;
        admissionGate = null;
        if (gate != null) gate.release();
        resources.clear();
        onSorted = null;
        onPayload = null;
        failPrivateClose = false;
        closeFaults = 0;
        countComponents = false;
        componentWork.set(0);
        failPrivateBuild = false;
        keyWork.set(0);
    }

    public static synchronized List<Resource> snapshot() {
        return new ArrayList<>(resources);
    }

    private static boolean ordinaryFactory() {
        return StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
            frame.getClassName().endsWith(".UserOwnedTransport$") || frame.getClassName().matches(".*\\.V[12](Sync|Async)ClientFactory\\$Default")));
    }

    public static synchronized void acquired(Object resource, String kind) {
        resources.add(new Resource(kind, resource, ordinaryFactory()));
    }

    public static synchronized void closing(Object instance) {
        for (Resource r : resources) {
            if (r.instance == instance) r.closes++;
        }
    }

    public static synchronized void afterClose(Object instance) {
        if (!failPrivateClose) return;
        for (Resource r : resources) {
            if (r.instance == instance && !r.ordinary && r.kind.equals("sdk")) {
                failPrivateClose = false;
                closeFaults++;
                throw new IllegalStateException("injected after dedicated SDK close");
            }
        }
    }

    private static boolean marked(Object component) {
        return component instanceof String && ((String) component).startsWith("copy-");
    }

    public static void compareComponents(Object left, Object right) {
        if (countComponents && (marked(left) || marked(right))) componentWork.incrementAndGet();
    }

    public static void hashComponent(Object component) {
        if (countComponents && marked(component)) componentWork.incrementAndGet();
    }

    public static void afterConfiguration() {
        if (failPrivateBuild && !ordinaryFactory()) {
            failPrivateBuild = false;
            throw new IllegalStateException("injected dedicated SDK build failure");
        }
    }

    public static void keyOperation() {
        keyWork.incrementAndGet();
    }

    public static void premain(String args, Instrumentation instrumentation) {
        installed = true;
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                    ProtectionDomain protection, byte[] bytes) {
                if (name == null) return null;
                String kind = kindOf(name);
                boolean keys = KeyWorkVisitor.inKeyPath(name);
                if (kind == null && !keys) return null;
                ClassReader reader = new ClassReader(bytes);
                ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
                reader.accept(new ClassVisitor(Opcodes.ASM7, writer) {
                    @Override
                    public MethodVisitor visitMethod(int access, String method, String descriptor,
                                                     String signature, String[] exceptions) {
                        MethodVisitor original = super.visitMethod(access, method, descriptor, signature, exceptions);
                        MethodVisitor sites = keys ? new KeyWorkVisitor(original) : original;
                        if (kind == null || (access & Opcodes.ACC_BRIDGE) != 0) return sites;
                        return observe(sites, kind, method);
                    }
                }, 0);
                return writer.toByteArray();
            }
        });
    }

    private static String kindOf(String name) {
        if (name.equals("com/github/j5ik2o/pekko/persistence/dynamodb/journal/dao/OneAttemptLowerDelete")) return "admission";
        if (name.equals("com/github/j5ik2o/pekko/persistence/dynamodb/ddb/DdbValue$Bin")
                || name.equals("com/github/j5ik2o/pekko/persistence/dynamodb/journal/JournalRow")) return "payload";
        if (name.equals("com/github/j5ik2o/pekko/persistence/dynamodb/ddb/AttributeMap")) return "key";
        if (name.startsWith("com/amazonaws/services/dynamodbv2/AmazonDynamoDB") && name.endsWith("ClientBuilder"))
            return "sdk";
        if (name.startsWith("software/amazon/awssdk/services/dynamodb/DefaultDynamoDb") && name.endsWith("ClientBuilder"))
            return "sdk";
        if (name.endsWith("/NettyNioAsyncHttpClient$DefaultBuilder") || name.endsWith("/ApacheHttpClient$DefaultBuilder"))
            return "http";
        if (name.endsWith("/SdkEventLoopGroup$DefaultBuilder")) return "group";
        if (name.equals("com/amazonaws/services/dynamodbv2/AmazonDynamoDBClient")) return "v1 shutdown";
        if (name.endsWith("/NettyNioAsyncHttpClient") || name.endsWith("/ApacheHttpClient")
            || name.endsWith("/DefaultDynamoDbAsyncClient") || name.endsWith("/DefaultDynamoDbClient"))
            return "close";
        return null;
    }

    private static MethodVisitor observe(MethodVisitor output, String kind, String method) {
        boolean key = kind.equals("key") && (method.equals("sorted") || method.equals("equals"));
        boolean sdk = kind.equals("sdk") && (method.equals("build") || method.equals("buildClient"));
        boolean constructed = sdk || (kind.equals("http") && method.equals("buildWithDefaults"))
                                  || (kind.equals("group") && method.equals("build"));
        boolean close = (kind.equals("close") && method.equals("close"))
                     || (kind.equals("v1 shutdown") && method.equals("shutdown"));
        boolean admission = kind.equals("admission") && method.equals("run");
        boolean payload = kind.equals("payload") && method.equals("<init>");
        if (!key && !constructed && !close && !admission && !payload) return output;
        return new MethodVisitor(Opcodes.ASM7, output) {
            @Override
            public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                if (payload && opcode == Opcodes.PUTFIELD && (name.equals("message") || name.equals("value"))) {
                    super.visitInsn(Opcodes.DUP);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "payload", "(Ljava/lang/Object;)V", false);
                }
                super.visitFieldInsn(opcode, owner, name, descriptor);
            }

            @Override
            public void visitCode() {
                super.visitCode();
                if (admission) super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "beforeAcquire", "()V", false);
                if (key && method.equals("sorted")) {
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "normalized", "(Ljava/lang/Object;)V", false);
                }
                if (key) super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "keyOperation", "()V", false);
                if (close) {
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "closing", "(Ljava/lang/Object;)V", false);
                }
            }

            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                if (sdk && (name.equals("syncClientConfiguration") || name.equals("asyncClientConfiguration"))) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "afterConfiguration", "()V", false);
                }
            }

            @Override
            public void visitInsn(int opcode) {
                if (close && opcode == Opcodes.RETURN) {
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "afterClose", "(Ljava/lang/Object;)V", false);
                }
                if (constructed && opcode == Opcodes.ARETURN) {
                    super.visitInsn(Opcodes.DUP);
                    super.visitLdcInsn(kind);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "acquired", "(Ljava/lang/Object;Ljava/lang/String;)V", false);
                }
                super.visitInsn(opcode);
            }
        };
    }
}
