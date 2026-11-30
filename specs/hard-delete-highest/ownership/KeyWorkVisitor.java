package ownership;

import jdk.internal.org.objectweb.asm.MethodVisitor;
import jdk.internal.org.objectweb.asm.Opcodes;

/** Count typed string components at the comparison or hash call site, even when the key is already normalized. */
final class KeyWorkVisitor extends MethodVisitor {
    private static final String AGENT = "ownership/OwnershipAgent";

    KeyWorkVisitor(MethodVisitor delegate) {
        super(Opcodes.ASM7, delegate);
    }

    static boolean inKeyPath(String name) {
        return name.startsWith("com/github/j5ik2o/pekko/persistence/dynamodb/")
            || name.startsWith("scala/Tuple") || name.startsWith("scala/runtime/")
            || name.startsWith("scala/math/Ordering") || name.startsWith("scala/util/hashing/");
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String method, String descriptor, boolean isInterface) {
        boolean instance = opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE;
        boolean equals = method.equals("equals") && descriptor.equals("(Ljava/lang/Object;)Z");
        boolean compares = method.equals("compareTo") &&
            (descriptor.equals("(Ljava/lang/Object;)I") || descriptor.equals("(Ljava/lang/String;)I"));
        boolean pair = (method.equals("equals") || method.equals("equals2") || method.equals("compare"))
            && (descriptor.equals("(Ljava/lang/Object;Ljava/lang/Object;)Z")
             || descriptor.equals("(Ljava/lang/String;Ljava/lang/String;)I"));
        if ((instance && (equals || compares)) || pair) {
            super.visitInsn(Opcodes.DUP2);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, AGENT, "compareComponents",
                "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
        } else if ((instance && method.equals("hashCode") && descriptor.equals("()I"))
                || (method.equals("anyHash") && descriptor.equals("(Ljava/lang/Object;)I"))) {
            super.visitInsn(Opcodes.DUP);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, AGENT, "hashComponent", "(Ljava/lang/Object;)V", false);
        }
        super.visitMethodInsn(opcode, owner, method, descriptor, isInterface);
    }
}
