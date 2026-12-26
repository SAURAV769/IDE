package com.saurav.jkbuilder;

import android.content.Context;

import dalvik.system.DexClassLoader;

import java.io.*;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * On-device build pipeline:
 *   aapt2 compile/link -> kotlinc (optional) -> ECJ (Java) -> D8 -> aligned APK -> sign.
 *
 * Toolchain app ke assets/toolchain/ mein hota hai (fallback: /sdcard/JKBuilder/toolchain).
 * Files: aapt2 + uski .so libs, android.jar, ecj-dex.jar, d8-dex.jar, apksig-dex.jar,
 *        debug.p12 (alias "key", password "android"), optional kotlin-compiler-dex.jar + kotlin-stdlib.jar.
 *
 * Project layout:
 *   <project>/AndroidManifest.xml, java/ (.java/.kt), res/, assets/, libs/*.jar
 * Output: <project>/build/app-signed.apk
 */
public class BuildEngine {
    public interface Logger { void log(String msg); }

    private static final File TOOLCHAIN_SRC = new File("/sdcard/JKBuilder/toolchain");
    private static final int MIN_SDK = 21;
    private static final int TARGET_SDK = 33;

    private final Context ctx;
    private final File project;
    private final Logger out;
    private final File tools;
    private final File build;
    private ClassLoader toolLoader;

    public BuildEngine(Context ctx, File project, Logger out) {
        this.ctx = ctx;
        this.project = project;
        this.out = out;
        this.tools = new File(ctx.getFilesDir(), "toolchain");
        this.build = new File(project, "build");
    }

    public File build() throws Exception {
        step("Checking project");
        File manifest = new File(project, "AndroidManifest.xml");
        File srcDir = new File(project, "java");
        File resDir = new File(project, "res");
        if (!manifest.exists()) throw new IOException("AndroidManifest.xml nahi mila: " + manifest);
        if (!srcDir.isDirectory()) throw new IOException("java/ folder nahi mila: " + srcDir);

        deleteRec(build);
        File gen = mk(new File(build, "gen"));
        File classes = mk(new File(build, "classes"));
        File dexOut = mk(new File(build, "dex"));

        step("Preparing toolchain");
        prepareToolchain();
        requireTools("aapt2", "android.jar", "ecj-dex.jar", "d8-dex.jar", "apksig-dex.jar", "debug.p12");
        File androidJar = new File(tools, "android.jar");

        // 1) Resources
        File baseApk = new File(build, "base.apk");
        if (resDir.isDirectory()) {
            step("aapt2 compile");
            File resZip = new File(build, "res.zip");
            run(tools + "/aapt2", "compile", "--dir", resDir.getPath(), "-o", resZip.getPath());
            step("aapt2 link");
            List<String> link = new ArrayList<>();
            add(link, tools + "/aapt2", "link", "-I", androidJar.getPath(),
                    "--manifest", manifest.getPath(), "--java", gen.getPath(),
                    "--min-sdk-version", String.valueOf(MIN_SDK),
                    "--target-sdk-version", String.valueOf(TARGET_SDK),
                    "--version-code", "1", "--version-name", "1.0",   // sirf jab manifest mein na ho
                    "--auto-add-overlay", "-o", baseApk.getPath(), "-R", resZip.getPath());
            File assets = new File(project, "assets");
            if (assets.isDirectory()) add(link, "-A", assets.getPath());
            run(link.toArray(new String[0]));
        } else {
            step("aapt2 link (no res)");
            run(tools + "/aapt2", "link", "-I", androidJar.getPath(),
                    "--manifest", manifest.getPath(),
                    "--min-sdk-version", String.valueOf(MIN_SDK),
                    "--target-sdk-version", String.valueOf(TARGET_SDK),
                    "--version-code", "1", "--version-name", "1.0",
                    "-o", baseApk.getPath());
        }

        // 2) Sources
        List<File> javaFiles = new ArrayList<>();
        List<File> ktFiles = new ArrayList<>();
        collect(srcDir, javaFiles, ktFiles);
        collect(gen, javaFiles, ktFiles);
        log("Java files: " + javaFiles.size() + ", Kotlin files: " + ktFiles.size());
        if (javaFiles.isEmpty() && ktFiles.isEmpty()) throw new IOException("Koi source file nahi mili");

        List<String> extraCp = new ArrayList<>();   // android.jar ke alawa
        List<File> libJars = new ArrayList<>();
        File libs = new File(project, "libs");
        if (libs.isDirectory()) {
            File[] fl = libs.listFiles();
            if (fl != null) for (File f : fl) if (f.getName().endsWith(".jar")) {
                extraCp.add(f.getPath());
                libJars.add(f);
            }
        }

        // 3) Kotlin (experimental)
        if (!ktFiles.isEmpty()) {
            step("kotlinc (experimental)");
            requireTools("kotlin-compiler-dex.jar", "kotlin-stdlib.jar");
            File stdlib = new File(tools, "kotlin-stdlib.jar");
            List<String> a = new ArrayList<>();
            List<String> kcp = new ArrayList<>(extraCp);
            kcp.add(androidJar.getPath());
            kcp.add(stdlib.getPath());
            add(a, "-no-stdlib", "-no-reflect", "-jvm-target", "1.8",
                    "-classpath", join(kcp, ":"), "-d", classes.getPath());
            for (File f : ktFiles) a.add(f.getPath());
            for (File f : javaFiles) a.add(f.getPath());
            compileKotlin(a);
            extraCp.add(classes.getPath());
            extraCp.add(stdlib.getPath());
            libJars.add(stdlib);
        }

        // 4) Java (ECJ)
        if (!javaFiles.isEmpty()) {
            step("ECJ (Java compile)");
            List<String> a = new ArrayList<>();
            add(a, "-source", "1.8", "-target", "1.8", "-encoding", "UTF-8", "-nowarn", "-proc:none",
                    "-bootclasspath", androidJar.getPath());
            if (!extraCp.isEmpty()) add(a, "-cp", join(extraCp, ":"));
            add(a, "-d", classes.getPath());
            for (File f : javaFiles) a.add(f.getPath());
            compileJava(a);
        }
        if (countFiles(classes) == 0) throw new IOException("Koi .class file nahi bani");

        // 5) D8
        step("D8 (dex)");
        File classesJar = new File(build, "classes.jar");
        zipDir(classes, classesJar);
        List<String> d = new ArrayList<>();
        add(d, "--lib", androidJar.getPath(), "--min-api", String.valueOf(MIN_SDK),
                "--output", dexOut.getPath(), classesJar.getPath());
        for (File j : libJars) d.add(j.getPath());
        runD8(d);
        if (!new File(dexOut, "classes.dex").exists()) throw new IOException("D8 ne classes.dex nahi banayi");

        // 6) Pack (resources.arsc stored + 4-byte aligned)
        step("Packing APK");
        File unsigned = new File(build, "app-unsigned.apk");
        addDexToApk(baseApk, dexOut, unsigned);

        // 7) Sign
        step("Signing (v1+v2)");
        File signed = new File(build, "app-signed.apk");
        sign(unsigned, signed);
        return signed;
    }

    // ---------- compilers (in-process, System.exit se bachte hue) ----------

    private void compileJava(List<String> args) throws Exception {
        ClassLoader cl = loader();
        Class<?> mainC = cl.loadClass("org.eclipse.jdt.internal.compiler.batch.Main");
        Class<?> progC = cl.loadClass("org.eclipse.jdt.core.compiler.CompilationProgress");
        Constructor<?> k = mainC.getConstructor(PrintWriter.class, PrintWriter.class,
                boolean.class, Map.class, progC);
        PrintWriter pw = logWriter();
        boolean ok;
        try {
            Object m = k.newInstance(pw, pw, false, null, null);
            ok = (Boolean) mainC.getMethod("compile", String[].class)
                    .invoke(m, (Object) args.toArray(new String[0]));
        } catch (InvocationTargetException e) {
            throw new IOException("ECJ crash: " + root(e));
        } finally {
            pw.flush();
        }
        if (!ok) throw new IOException("Java compile errors (upar log dekho)");
    }

    private void runD8(List<String> args) throws Exception {
        ClassLoader cl = loader();
        PrintStream oldErr = System.err, oldOut = System.out;
        PrintStream ps = logStream();
        System.setErr(ps); System.setOut(ps);
        try {
            Class<?> originC = cl.loadClass("com.android.tools.r8.origin.Origin");
            Object unknown = originC.getMethod("unknown").invoke(null);
            Class<?> cmdC = cl.loadClass("com.android.tools.r8.D8Command");
            Object builder = cmdC.getMethod("parse", String[].class, originC)
                    .invoke(null, args.toArray(new String[0]), unknown);
            Object cmd = builder.getClass().getMethod("build").invoke(builder);
            cl.loadClass("com.android.tools.r8.D8").getMethod("run", cmdC).invoke(null, cmd);
        } catch (InvocationTargetException e) {
            throw new IOException("D8 fail: " + root(e));
        } finally {
            ps.flush();
            System.setErr(oldErr); System.setOut(oldOut);
        }
    }

    private void compileKotlin(List<String> args) throws Exception {
        ClassLoader cl = loader();
        Class<?> k = cl.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
        PrintStream ps = logStream();
        try {
            Object inst = k.getDeclaredConstructor().newInstance();
            Method exec = k.getMethod("exec", PrintStream.class, String[].class);
            Object rc = exec.invoke(inst, ps, args.toArray(new String[0]));
            if (!"OK".equals(String.valueOf(rc))) throw new IOException("kotlinc result: " + rc);
        } catch (InvocationTargetException e) {
            throw new IOException("kotlinc crash: " + root(e));
        } finally {
            ps.flush();
        }
    }

    private void sign(File in, File outApk) throws Exception {
        File apksig = new File(tools, "apksig-dex.jar");
        File p12 = new File(tools, "debug.p12");
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        try (InputStream is = new FileInputStream(p12)) { ks.load(is, "android".toCharArray()); }
        java.security.PrivateKey key = (java.security.PrivateKey) ks.getKey("key", "android".toCharArray());
        java.security.cert.X509Certificate cert = (java.security.cert.X509Certificate) ks.getCertificate("key");

        ClassLoader cl = loader();
        try {
            Class<?> cfgC = cl.loadClass("com.android.apksig.ApkSigner$SignerConfig$Builder");
            Object cfgB = cfgC.getConstructor(String.class, java.security.PrivateKey.class, List.class)
                    .newInstance("CERT", key, java.util.Collections.singletonList(cert));
            Object cfg = cfgC.getMethod("build").invoke(cfgB);

            Class<?> bC = cl.loadClass("com.android.apksig.ApkSigner$Builder");
            Object b = bC.getConstructor(List.class).newInstance(java.util.Collections.singletonList(cfg));
            bC.getMethod("setInputApk", File.class).invoke(b, in);
            bC.getMethod("setOutputApk", File.class).invoke(b, outApk);
            bC.getMethod("setMinSdkVersion", int.class).invoke(b, MIN_SDK);
            Object signer = bC.getMethod("build").invoke(b);
            signer.getClass().getMethod("sign").invoke(signer);
        } catch (InvocationTargetException e) {
            throw new IOException("Signing fail: " + root(e));
        }
    }

    // ---------- toolchain ----------

    private void prepareToolchain() throws IOException {
        String[] names = null;
        try { names = ctx.getAssets().list("toolchain"); } catch (IOException ignored) {}
        File marker = new File(tools, ".ready");
        if (names != null && names.length > 0) {
            long stamp = 0;
            try {
                stamp = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
            } catch (Exception ignored) {}
            String want = String.valueOf(stamp);
            String have = marker.exists() ? readText(marker) : "";
            if (!want.equals(have)) {
                log("Toolchain app ke andar se extract ho raha hai...");
                deleteRec(tools);
                tools.mkdirs();
                for (String n : names) {
                    if (n.startsWith(".")) continue;
                    try (InputStream is = ctx.getAssets().open("toolchain/" + n);
                         OutputStream os = new FileOutputStream(new File(tools, n))) {
                        pipe(is, os);
                    }
                }
                writeText(marker, want);
            }
        } else {
            if (!TOOLCHAIN_SRC.isDirectory())
                throw new IOException("Toolchain nahi mila. assets/toolchain/ mein rakho ya " + TOOLCHAIN_SRC);
            tools.mkdirs();
            File[] files = TOOLCHAIN_SRC.listFiles();
            if (files != null) for (File f : files) {
                File dst = new File(tools, f.getName());
                if (!dst.exists() || dst.length() != f.length()) {
                    dst.delete();
                    copy(f, dst);
                }
            }
        }
        new File(tools, "aapt2").setExecutable(true, false);
        File[] all = tools.listFiles();
        if (all != null) for (File f : all) {
            String n = f.getName();
            if (n.endsWith(".jar") || n.endsWith(".so")) f.setReadOnly();  // Android 14+: dex jar read-only
        }
    }

    private void requireTools(String... names) throws IOException {
        for (String n : names)
            if (!new File(tools, n).exists())
                throw new IOException("Toolchain mein " + n + " nahi hai. setup-toolchain.sh chalao aur app dobara build karo.");
    }

    private ClassLoader loader() {
        if (toolLoader != null) return toolLoader;
        StringBuilder path = new StringBuilder();
        File[] fs = tools.listFiles();
        if (fs != null) for (File f : fs) {
            String n = f.getName();
            if (n.endsWith(".jar") && !n.equals("android.jar") && !n.equals("kotlin-stdlib.jar")) {
                if (path.length() > 0) path.append(':');
                path.append(f.getPath());
            }
        }
        toolLoader = new DexClassLoader(path.toString(), ctx.getCodeCacheDir().getPath(), null,
                ctx.getClassLoader());
        return toolLoader;
    }

    // ---------- APK ----------

    private static class Counting extends FilterOutputStream {
        long n;
        Counting(OutputStream o) { super(o); }
        @Override public void write(int b) throws IOException { out.write(b); n++; }
        @Override public void write(byte[] b, int o, int l) throws IOException { out.write(b, o, l); n += l; }
    }

    private void addDexToApk(File baseApk, File dexDir, File outApk) throws IOException {
        try (ZipFile zf = new ZipFile(baseApk);
             Counting co = new Counting(new FileOutputStream(outApk));
             ZipOutputStream zo = new ZipOutputStream(co)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                ZipEntry ne = new ZipEntry(name);
                if (e.getMethod() == ZipEntry.STORED) {
                    ne.setMethod(ZipEntry.STORED);
                    ne.setSize(e.getSize());
                    ne.setCompressedSize(e.getSize());
                    ne.setCrc(e.getCrc());
                    long base = co.n + 30 + name.getBytes("UTF-8").length;
                    int pad = (int) ((4 - (base % 4)) % 4);
                    if (pad != 0) {
                        int len = pad + 4;
                        byte[] ex = new byte[len];
                        ex[0] = 0x35; ex[1] = (byte) 0xD9;       // zipalign padding extra
                        ex[2] = (byte) (len - 4); ex[3] = 0;
                        ne.setExtra(ex);
                    }
                }
                zo.putNextEntry(ne);
                try (InputStream is = zf.getInputStream(e)) { pipe(is, zo); }
                zo.closeEntry();
            }
            File[] dexes = dexDir.listFiles();
            if (dexes != null) for (File d : dexes) if (d.getName().endsWith(".dex")) {
                zo.putNextEntry(new ZipEntry(d.getName()));
                try (InputStream is = new FileInputStream(d)) { pipe(is, zo); }
                zo.closeEntry();
            }
        }
    }

    // ---------- helpers ----------

    private void run(String... cmd) throws Exception {
        log("$ " + join(java.util.Arrays.asList(cmd), " "));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", tools.getPath());   // aapt2 ki bundled .so libs
        Process p = pb.start();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String l; while ((l = r.readLine()) != null) log(l);
        }
        int code = p.waitFor();
        if (code != 0) throw new IOException(new File(cmd[0]).getName() + " exit code " + code);
    }

    private PrintStream logStream() {
        return new PrintStream(new OutputStream() {
            final StringBuilder line = new StringBuilder();
            @Override public void write(int b) {
                if (b == '\n') { out.log(line.toString()); line.setLength(0); }
                else if (b != '\r') line.append((char) b);
            }
            @Override public void flush() {
                if (line.length() > 0) { out.log(line.toString()); line.setLength(0); }
            }
        }, true);
    }

    private PrintWriter logWriter() {
        return new PrintWriter(new Writer() {
            final StringBuilder line = new StringBuilder();
            @Override public void write(char[] c, int o, int l) {
                for (int i = o; i < o + l; i++) {
                    if (c[i] == '\n') { out.log(line.toString()); line.setLength(0); }
                    else if (c[i] != '\r') line.append(c[i]);
                }
            }
            @Override public void flush() {
                if (line.length() > 0) { out.log(line.toString()); line.setLength(0); }
            }
            @Override public void close() { flush(); }
        }, true);
    }

    private static String root(InvocationTargetException e) {
        Throwable t = e.getCause() != null ? e.getCause() : e;
        return t.toString();
    }

    private void collect(File dir, List<File> java, List<File> kt) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collect(f, java, kt);
            else if (f.getName().endsWith(".java")) java.add(f);
            else if (f.getName().endsWith(".kt")) kt.add(f);
        }
    }

    private static int countFiles(File dir) {
        int n = 0;
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) n += f.isDirectory() ? countFiles(f) : 1;
        return n;
    }

    private void zipDir(File dir, File jar) throws IOException {
        try (ZipOutputStream zo = new ZipOutputStream(new FileOutputStream(jar))) {
            zipRec(dir, dir, zo);
        }
    }

    private void zipRec(File root, File f, ZipOutputStream zo) throws IOException {
        File[] fs = f.listFiles();
        if (fs == null) return;
        for (File c : fs) {
            if (c.isDirectory()) zipRec(root, c, zo);
            else {
                String name = root.toURI().relativize(c.toURI()).getPath();
                zo.putNextEntry(new ZipEntry(name));
                try (InputStream is = new FileInputStream(c)) { pipe(is, zo); }
                zo.closeEntry();
            }
        }
    }

    private static void copy(File a, File b) throws IOException {
        try (InputStream is = new FileInputStream(a); OutputStream os = new FileOutputStream(b)) { pipe(is, os); }
    }

    private static void pipe(InputStream is, OutputStream os) throws IOException {
        byte[] buf = new byte[16384]; int n;
        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
    }

    private static File mk(File d) { d.mkdirs(); return d; }

    private static String readText(File f) {
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String l = r.readLine();
            return l == null ? "" : l;
        } catch (IOException e) { return ""; }
    }

    private static void writeText(File f, String s) throws IOException {
        try (FileWriter w = new FileWriter(f)) { w.write(s); }
    }

    private static void deleteRec(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteRec(c);
        f.delete();
    }

    private static void add(List<String> l, String... s) { for (String x : s) l.add(x); }

    private static String join(List<String> a, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.size(); i++) { if (i > 0) sb.append(sep); sb.append(a.get(i)); }
        return sb.toString();
    }

    private void step(String s) { log("\n▶ " + s); }
    private void log(String s) { out.log(s); }
}
