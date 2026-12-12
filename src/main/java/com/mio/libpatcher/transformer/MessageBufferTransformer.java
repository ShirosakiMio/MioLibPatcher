package com.mio.libpatcher.transformer;

import com.mio.libpatcher.util.LogUtil;
import javassist.CtClass;
import javassist.CtConstructor;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.Opcode;

import java.util.ArrayList;
import java.util.List;

/**
 * msgpack-core 0.9.x 在 {@code java.runtime.name} 包含 "android" 时，会跳过 Unsafe 检测，
 * 强制使用基于 ByteBuffer 的 MessageBufferU。部分模组（如 MTR）打包时剔除了 MessageBufferU，
 * 会导致 MessageBuffer 静态初始化抛出 ClassNotFoundException。
 *
 * <p>这里把类初始化中用于匹配的 "android" 字符串常量替换为同类中已有的、不含 "android" 的
 * 字符串常量，使该判定恒为 false，回退到 Unsafe 实现。目标类可能被模组重定位
 * （如 {@code org.mtr.libraries.org.msgpack...}），因此按类名后缀匹配。
 */
public class MessageBufferTransformer implements BaseTransformer {

    private static final String ANDROID = "android";
    private static final String PREFERRED = "false";

    @Override
    public String getTargetClassName() {
        return "org.msgpack.core.buffer.MessageBuffer";
    }

    @Override
    public boolean isTargetClass(String className) {
        return className.replace('/', '.').endsWith(".msgpack.core.buffer.MessageBuffer");
    }

    @Override
    public void transform(CtClass clazz) throws Throwable {
        CtConstructor initializer = clazz.getClassInitializer();
        if (initializer == null) {
            return;
        }
        CodeAttribute code = initializer.getMethodInfo().getCodeAttribute();
        if (code == null) {
            return;
        }
        ConstPool constPool = clazz.getClassFile().getConstPool();
        CodeIterator iterator = code.iterator();
        List<int[]> targets = new ArrayList<>();
        List<int[]> candidates = new ArrayList<>();
        while (iterator.hasNext()) {
            int pos = iterator.next();
            int opcode = iterator.byteAt(pos);
            int index;
            if (opcode == Opcode.LDC) {
                index = iterator.byteAt(pos + 1);
            } else if (opcode == Opcode.LDC_W) {
                index = iterator.u16bitAt(pos + 1);
            } else {
                continue;
            }
            String value = stringConstant(constPool, index);
            if (value == null) {
                continue;
            }
            if (ANDROID.equals(value)) {
                targets.add(new int[]{pos, opcode});
            } else if (!value.isEmpty() && !value.toLowerCase().contains(ANDROID)) {
                candidates.add(new int[]{index, PREFERRED.equals(value) ? 0 : 1});
            }
        }
        if (targets.isEmpty() || candidates.isEmpty()) {
            return;
        }
        candidates.sort((left, right) -> Integer.compare(left[1], right[1]));
        for (int[] target : targets) {
            int replacement = chooseCandidate(candidates, target[1] == Opcode.LDC);
            if (replacement < 0) {
                LogUtil.error("No suitable string constant to replace \"android\" in "
                        + clazz.getName());
                return;
            }
            if (target[1] == Opcode.LDC_W) {
                iterator.writeByte(replacement >>> 8, target[0] + 1);
                iterator.writeByte(replacement & 0xFF, target[0] + 2);
            } else {
                iterator.writeByte(replacement, target[0] + 1);
            }
        }
    }

    private static int chooseCandidate(List<int[]> candidates, boolean ldc) {
        for (int[] candidate : candidates) {
            if (!ldc || candidate[0] <= 0xFF) {
                return candidate[0];
            }
        }
        return -1;
    }

    private static String stringConstant(ConstPool constPool, int index) {
        try {
            return constPool.getStringInfo(index);
        } catch (RuntimeException ignored) {
            // 非字符串常量（类、方法句柄等）不会命中目标
            return null;
        }
    }
}
