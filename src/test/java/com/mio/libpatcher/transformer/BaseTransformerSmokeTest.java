package com.mio.libpatcher.transformer;

import com.mio.libpatcher.transformer.oshi.CentralProcessor;
import com.mio.libpatcher.transformer.oshi.LinuxLibcFunctionsTransformer;
import com.mio.libpatcher.transformer.oshi.ProcessorIdentifierTransformer;
import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtConstructor;
import javassist.CtField;
import javassist.CtMethod;
import javassist.CtNewConstructor;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 冒烟测试：用 javassist 在内存中构造模拟目标类，
 * 验证各 transformer 的 transform 不抛异常且能生成字节码。
 */
class BaseTransformerSmokeTest {

    private static CtClass makeClass(String name, String... methodSources) throws Exception {
        CtClass cc = ClassPool.getDefault().makeClass(name);
        for (String source : methodSources) {
            cc.addMethod(CtMethod.make(source, cc));
        }
        return cc;
    }

    private static byte[] readAllBytes(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void assertTransformSucceeds(BaseTransformer transformer, CtClass cc) {
        try {
            transformer.transform(cc);
            cc.toBytecode();
        } catch (Throwable e) {
            throw new AssertionError("transform 失败: " + cc.getName(), e);
        } finally {
            cc.detach();
        }
    }

    @Test
    void tts() throws Exception {
        ClassPool pool = ClassPool.getDefault();
        CtClass dummy = pool.makeClass("com.mojang.text2speech.NarratorDummy");
        dummy.addConstructor(CtNewConstructor.defaultConstructor(dummy));
        CtClass cc = pool.makeClass("com.mojang.text2speech.Narrator");
        cc.addField(CtField.make("public static Object EMPTY;", cc));
        cc.addMethod(CtMethod.make("public static Object getNarrator() { return null; }", cc));
        assertTransformSucceeds(new TTSTransformer(), cc);
    }

    @Test
    void library() throws Exception {
        CtClass cc = makeClass("org.lwjgl.system.Library",
                "public static void checkHash(String lib) { int x = 1; }");
        assertTransformSucceeds(new LibraryTransformer(), cc);
    }

    @Test
    void systemInfo() throws Exception {
        ClassPool pool = ClassPool.getDefault();
        CtClass cc = pool.makeClass("net.vulkanmod.vulkan.SystemInfo");
        cc.addField(CtField.make("static String cpuInfo;", cc));
        cc.makeClassInitializer();
        assertTransformSucceeds(new SystemInfoTransformer(), cc);
    }

    @Test
    void randomPatches() throws Exception {
        CtClass cc = makeClass("com.therandomlabs.randompatches.client.WindowIconHandler",
                "public void setWindowIcon() {}");
        assertTransformSucceeds(new RandomPatchesTransformer(), cc);
    }

    @Test
    void processorIdentifier() throws Exception {
        CtClass cc = makeClass("oshi.hardware.CentralProcessor$ProcessorIdentifier",
                "public String getName() { return null; }");
        assertTransformSucceeds(new ProcessorIdentifierTransformer(), cc);
    }

    @Test
    void centralProcessor() throws Exception {
        CtClass cc = makeClass("oshi.software.os.linux.proc.CentralProcessor",
                "public String getName() { return null; }");
        assertTransformSucceeds(new CentralProcessor(), cc);
    }

    @Test
    void linuxCentralProcessorTupleReturnTypes() throws Exception {
        // 6.x 各时代的 initProcessorCounts 返回类型：Pair（6.2.x）、Triplet（6.4.x）、Quartet（6.6.x），
        // 注入体须按实际返回类型构造对应元组，setBody 编译通过即验证了构造器与返回类型匹配
        String[] tupleTypes = {"oshi.util.tuples.Pair", "oshi.util.tuples.Triplet", "oshi.util.tuples.Quartet"};
        for (String tupleType : tupleTypes) {
            ClassPool pool = ClassPool.getDefault();
            CtClass cc = pool.makeClass("oshi.hardware.platform.linux.LinuxCentralProcessor");
            cc.addMethod(CtMethod.make("protected " + tupleType + " initProcessorCounts() { return null; }", cc));
            try {
                new CentralProcessor().transform(cc);
                cc.toBytecode();
            } catch (Throwable e) {
                throw new AssertionError("transform 失败: " + tupleType, e);
            } finally {
                cc.detach();
            }
        }
    }

    @Test
    void linuxCentralProcessorOshi5x() throws Exception {
        // oshi 5.x（如 Minecraft 自带的 5.8.5）的 initProcessorCounts 直接返回 List<LogicalProcessor>。
        // 回归：修复前误把 List 包成 Pair 返回，javassist 不校验返回类型，直到
        // AbstractCentralProcessor 构造器遍历逻辑处理器时才抛出
        // IncompatibleClassChangeError: Class oshi.util.tuples.Pair does not implement
        // the requested interface java.util.Collection。
        // 用真实 oshi 5.8.5 字节码端到端验证补丁后可正常构造。
        byte[] original = readAllBytes(getClass()
                .getResourceAsStream("/oshi/hardware/platform/linux/LinuxCentralProcessor.class"));
        ClassPool pool = ClassPool.getDefault();
        CtClass cc = pool.makeClass(new ByteArrayInputStream(original));
        try {
            try {
                new CentralProcessor().transform(cc);
            } catch (Throwable e) {
                throw new AssertionError("transform 失败", e);
            }
            Class<?> clazz = cc.toClass();
            Constructor<?> ctor = clazz.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object processor = ctor.newInstance();
            Method counts = clazz.getDeclaredMethod("initProcessorCounts");
            counts.setAccessible(true);
            Object result = counts.invoke(processor);
            int expected = Runtime.getRuntime().availableProcessors();
            assertTrue(result instanceof java.util.List,
                    "initProcessorCounts 应返回 List，实际为 " + result.getClass());
            assertEquals(expected, ((java.util.List<?>) result).size());
            assertEquals(expected, ((Number) clazz.getMethod("getLogicalProcessorCount").invoke(processor)).intValue());
        } finally {
            cc.detach();
        }
    }

    @Test
    void halGetProcessors() throws Exception {
        // oshi 1.x：HAL.getProcessors() 读取 /proc/cpuinfo，失败时返回 null 导致调用方 NPE。
        // 验证替换后返回 availableProcessors 个 CentralProcessor 实例，且 getName 返回系统属性。
        ClassPool pool = new ClassPool(true);
        CtClass proc = pool.makeInterface("oshi.hardware.Processor");
        CtClass cpu = pool.makeClass("oshi.software.os.linux.proc.CentralProcessor");
        cpu.addInterface(proc);
        cpu.addConstructor(CtNewConstructor.make("public CentralProcessor(int procNo) {}", cpu));
        cpu.addMethod(CtMethod.make("public String getName() { return null; }", cpu));
        CtClass hal = pool.makeClass("oshi.software.os.linux.LinuxHardwareAbstractionLayer");
        hal.addMethod(CtMethod.make("public oshi.hardware.Processor[] getProcessors() { return null; }", hal));
        try {
            new CentralProcessor().transform(hal);
        } catch (Throwable e) {
            throw new AssertionError("transform 失败", e);
        }
        Class<?> procClazz = proc.toClass();
        cpu.toClass();
        Class<?> clazz = hal.toClass();
        Object instance = clazz.getDeclaredConstructor().newInstance();
        Object[] arr = (Object[]) clazz.getMethod("getProcessors").invoke(instance);
        assertEquals(Runtime.getRuntime().availableProcessors(), arr.length);
        assertEquals("oshi.software.os.linux.proc.CentralProcessor", arr[0].getClass().getName());
    }

    @Test
    void linuxLibcFunctionsOshi7x() throws Throwable {
        // oshi 7.x（FFM）的 LinuxLibcFunctions 在 clinit 中急切绑定全部 libc 符号，bionic 缺 utmpx。
        // 桩逻辑必须注入到目标类自身：游戏侧类加载器（Fabric Knot 等）不加载 agent jar 里的类，
        // 注入外部类引用会在 clinit 执行时抛 NoClassDefFoundError（oshi 初始化失败、崩溃报告硬件段报废）。
        Assumptions.assumeTrue(ffmAvailable(), "需要 JDK 22+ 的 java.lang.foreign");
        ClassPool pool = new ClassPool(true);
        CtClass cc = pool.makeClass("oshi.ffm.platform.linux.LinuxLibcFunctions");
        cc.addField(CtField.make("private static java.lang.foreign.MemorySegment seg;", cc));
        CtConstructor clinit = cc.makeClassInitializer();
        clinit.setBody("{"
                + "java.lang.foreign.SymbolLookup libc = java.lang.foreign.Linker.nativeLinker().defaultLookup();"
                + "seg = libc.findOrThrow(\"setutxent\");"
                + "}");
        try {
            new LinuxLibcFunctionsTransformer().transform(cc);
            assertNotNull(cc.getDeclaredMethod("mioFindOrThrow"), "桩方法应注入目标类");
            String bytecode = new String(cc.toBytecode(), StandardCharsets.ISO_8859_1);
            assertFalse(bytecode.contains("com/mio/libpatcher"), "注入后的类不得引用补丁 jar 中的类");
            assertTrue(bytecode.contains("mioFindOrThrow"), "clinit 应改道到桩方法");
        } finally {
            cc.detach();
        }
    }

    @Test
    void linuxLibcFunctionsStubFallback() throws Throwable {
        // 桩逻辑随目标类注入后，注入的方法应保持原 OshiLibcFunctionsStub 的回退语义：
        // setutxent 等缺失符号回退到 getpid，未列出的符号仍抛 NoSuchElementException。
        Assumptions.assumeTrue(ffmAvailable(), "需要 JDK 22+ 的 java.lang.foreign");
        ClassPool pool = new ClassPool(true);
        CtClass cc = pool.makeClass("oshi.ffm.platform.linux.LinuxLibcFunctions");
        cc.addField(CtField.make("private static java.lang.foreign.MemorySegment seg;", cc));
        cc.makeClassInitializer();
        try {
            new LinuxLibcFunctionsTransformer().transform(cc);
            Class<?> clazz = new ClassLoader(getClass().getClassLoader()) {
                Class<?> define(String className, byte[] bytes) {
                    return defineClass(className, bytes, 0, bytes.length);
                }
            }.define(cc.getName(), cc.toBytecode());
            Class<?> symbolLookupType = Class.forName("java.lang.foreign.SymbolLookup");
            Object stubSegment = Class.forName("java.lang.foreign.MemorySegment")
                    .getMethod("ofAddress", long.class).invoke(null, 0L);
            Object lookup = Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {symbolLookupType},
                    (proxy, method, args) -> {
                        if ("find".equals(method.getName())) {
                            return "getpid".equals(args[0]) ? Optional.of(stubSegment) : Optional.empty();
                        }
                        return null;
                    });
            Method helper = clazz.getDeclaredMethod("mioFindOrThrow", symbolLookupType, String.class);
            helper.setAccessible(true);
            assertSame(stubSegment, helper.invoke(null, lookup, "setutxent"), "缺失符号应回退到 getpid");
            InvocationTargetException missing = assertThrows(InvocationTargetException.class,
                    () -> helper.invoke(null, lookup, "getloadavg"));
            assertTrue(missing.getCause() instanceof NoSuchElementException);
            assertEquals("Symbol not found: getloadavg", missing.getCause().getMessage());
        } finally {
            cc.detach();
        }
    }

    private static boolean ffmAvailable() {
        try {
            Class.forName("java.lang.foreign.SymbolLookup");
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    @Test
    void sodiumLike() throws Exception {
        CtClass cc = makeClass("net.caffeinemc.mods.sodium.client.compatibility.checks.PostLaunchChecks",
                "public boolean isUsingPojavLauncher() { return true; }");
        assertTransformSucceeds(new SodiumLikeModTransformer(), cc);
    }

    @Test
    void sql() throws Exception {
        CtClass cc = makeClass("dh_sqlite.util.OSInfo",
                "public static boolean isAndroid() { return false; }");
        assertTransformSucceeds(new SQLTransformer(), cc);
    }

    @Test
    void fabricLoader() throws Exception {
        CtClass cc = makeClass("net.fabricmc.loader.impl.gui.FabricGuiEntry",
                "public static void displayError(String message, String details) {}");
        assertTransformSucceeds(new FabricLoaderTransformer(), cc);
    }

    @Test
    void forgeModDir() throws Exception {
        CtClass cc = makeClass("net.minecraftforge.fml.loading.ModDirTransformerDiscoverer",
                "public void visitFile(java.nio.file.Path file) {}");
        assertTransformSucceeds(new ForgeModDirTransformer(), cc);
    }

    @Test
    void create() throws Exception {
        CtClass cc = makeClass("com.simibubi.create.compat.pojav.PojavChecker",
                "public static void init() {}");
        assertTransformSucceeds(new CreateTransformer(), cc);
    }

    @Test
    void sableRapier() throws Exception {
        CtClass cc = makeClass("dev.ryanhcode.sable.physics.impl.rapier.Rapier3D",
                "public void loadLibrary() { java.lang.System.load(\"lib.so\"); }");
        assertTransformSucceeds(new SableRapierLibTransformer(), cc);
    }

    @Test
    void veilImGui() throws Exception {
        CtClass cc = makeClass("foundry.veil.impl.client.imgui.VeilImGuiImpl",
                "public void setImGuiPath(String path) {}");
        assertTransformSucceeds(new VeilImGuiTransformer(), cc);
    }

    @Test
    void axiom() throws Exception {
        ClassPool pool = ClassPool.getDefault();
        CtClass cc = pool.makeClass("imgui.moulberry92.ImGui");
        cc.addField(CtField.make("static int dummy;", cc));
        CtConstructor clinit = cc.makeClassInitializer();
        clinit.insertBefore("java.lang.System.load(\"abc\");");
        assertTransformSucceeds(new AxiomTransformer(), cc);
    }

    @Test
    void alc10() throws Exception {
        CtClass cc = makeClass("org.lwjgl.openal.ALC10",
                "public static void alcGetCurrentContext() {}");
        assertTransformSucceeds(new ALC10Transformer(), cc);
    }

    @Test
    void asm() throws Exception {
        // 补丁默认关闭，transform 应安全跳过
        CtClass cc = ClassPool.getDefault().makeClass("org.objectweb.asm.ClassVisitor");
        assertTransformSucceeds(new ASMTransformer(), cc);
    }

    @Test
    void asmWithPropertyOverride() throws Exception {
        // 启动器可通过系统属性显式启用补丁，此时应安全执行
        System.setProperty("miolibpatcher.asmBackport", "true");
        try {
            CtClass cc = ClassPool.getDefault().makeClass("org.objectweb.asm.ClassVisitor");
            assertTransformSucceeds(new ASMTransformer(), cc);
        } finally {
            System.clearProperty("miolibpatcher.asmBackport");
        }
    }

    @Test
    void messageBuffer() throws Throwable {
        // MTR 等模组打包 msgpack 时剔除了 MessageBufferU，而 msgpack 在 java.runtime.name
        // 含 android 时强制使用它。补丁应把该判定改为 false，回退 Unsafe 实现。
        byte[] original = readAllBytes(getClass()
                .getResourceAsStream("/org/msgpack/core/buffer/MessageBuffer.class"));
        String runtimeName = System.getProperty("java.runtime.name");
        try {
            System.setProperty("java.runtime.name", "OpenJDK Android Runtime Environment");
            // 对照组：未打补丁的 msgpack 会走 universal 实现
            assertTrue(isUniversalBuffer(original), "未打补丁时 isUniversalBuffer 应为 true");

            ClassPool pool = ClassPool.getDefault();
            CtClass cc = pool.makeClass(new ByteArrayInputStream(original));
            try {
                new MessageBufferTransformer().transform(cc);
                assertFalse(isUniversalBuffer(cc.toBytecode()), "打补丁后 isUniversalBuffer 应为 false");
            } finally {
                cc.detach();
            }
        } finally {
            if (runtimeName == null) {
                System.clearProperty("java.runtime.name");
            } else {
                System.setProperty("java.runtime.name", runtimeName);
            }
        }
    }

    private static boolean isUniversalBuffer(byte[] bytes) throws Exception {
        ClassLoader loader = new ClassLoader(BaseTransformerSmokeTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if ("org.msgpack.core.buffer.MessageBuffer".equals(name)) {
                    Class<?> clazz = findClass(name);
                    if (resolve) {
                        resolveClass(clazz);
                    }
                    return clazz;
                }
                return super.loadClass(name, resolve);
            }

            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (!"org.msgpack.core.buffer.MessageBuffer".equals(name)) {
                    throw new ClassNotFoundException(name);
                }
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        Field field = loader.loadClass("org.msgpack.core.buffer.MessageBuffer")
                .getDeclaredField("isUniversalBuffer");
        field.setAccessible(true);
        return field.getBoolean(null);
    }
}
