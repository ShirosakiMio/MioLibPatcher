package com.mio.libpatcher.transformer.oshi;

import com.mio.libpatcher.transformer.BaseTransformer;
import javassist.CannotCompileException;
import javassist.CtClass;
import javassist.CtConstructor;
import javassist.CtMethod;
import javassist.CtNewMethod;
import javassist.expr.ExprEditor;
import javassist.expr.MethodCall;

/**
 * oshi 7.x（FFM，MC 26.x 携带）：{@code LinuxLibcFunctions} 在静态初始化中急切绑定全部
 * libc 符号，bionic 缺少 utmpx 系列（setutxent 等）导致 {@code ExceptionInInitializerError}，
 * 连带 SystemReport 的 processor/memory/software 三组崩溃报告信息报废（其余符号 bionic 均有）。
 *
 * <p>把 clinit 里的 {@code findOrThrow} 调用改道到注入到目标类自身的 {@code mioFindOrThrow}：
 * 缺失符号回退到封闭表内的无害桩地址，其余符号行为不变。桩逻辑必须随目标类一起定义，
 * 不能放在补丁 jar 的独立类中——游戏侧类加载器（Fabric Knot 等）不会加载 agent jar 里的类，
 * clinit 执行时解析外部类引用会抛 {@code NoClassDefFoundError}。
 *
 * <p>仅影响 FFM 时代的类名，JNA 时代的 oshi（1.x~6.x）不含该类，补丁自然不触发。
 */
public class LinuxLibcFunctionsTransformer implements BaseTransformer {

    private static final String HELPER_METHOD = "mioFindOrThrow";

    /** 注入到目标类的桩方法：缺失符号回退到封闭表内的候选符号，未列出的符号保持原生抛错语义。 */
    private static final String HELPER_SOURCE = "private static java.lang.foreign.MemorySegment " + HELPER_METHOD
            + "(java.lang.foreign.SymbolLookup lookup, String name) {\n"
            + "    java.util.Optional found = lookup.find(name);\n"
            + "    if (found.isPresent()) return (java.lang.foreign.MemorySegment) found.get();\n"
            + "    String[] stubs;\n"
            + "    if (\"setutxent\".equals(name) || \"endutxent\".equals(name)\n"
            + "            || \"pututxline\".equals(name) || \"utmpxname\".equals(name)) {\n"
            + "        stubs = new String[] {\"getpid\"};\n"
            + "    } else if (\"getutxent\".equals(name)) {\n"
            + "        stubs = new String[] {\"getlogin\", \"dlerror\"};\n"
            + "    } else {\n"
            + "        stubs = null;\n"
            + "    }\n"
            + "    if (stubs != null) {\n"
            + "        for (int i = 0; i < stubs.length; i++) {\n"
            + "            java.util.Optional segment = lookup.find(stubs[i]);\n"
            + "            if (segment.isPresent()) return (java.lang.foreign.MemorySegment) segment.get();\n"
            + "        }\n"
            + "    }\n"
            + "    throw new java.util.NoSuchElementException(\"Symbol not found: \" + name);\n"
            + "}";

    @Override
    public String getTargetClassName() {
        return "oshi.ffm.platform.linux.LinuxLibcFunctions";
    }

    @Override
    public void transform(CtClass clazz) throws Throwable {
        CtConstructor clinit = clazz.getClassInitializer();
        if (clinit == null) {
            return;
        }
        addHelper(clazz);
        clinit.instrument(new ExprEditor() {
            @Override
            public void edit(MethodCall m) throws CannotCompileException {
                if (m.getMethodName().equals("findOrThrow")
                        && m.getClassName().equals("java.lang.foreign.SymbolLookup")) {
                    m.replace("{ $_ = " + HELPER_METHOD + "($0, $1); }");
                }
            }
        });
    }

    /** 目标类已含桩方法时不再重复添加（retransform 场景）。 */
    private static void addHelper(CtClass clazz) throws Throwable {
        for (CtMethod method : clazz.getDeclaredMethods(HELPER_METHOD)) {
            if (method.getParameterTypes().length == 2) {
                return;
            }
        }
        clazz.addMethod(CtNewMethod.make(HELPER_SOURCE, clazz));
    }
}
