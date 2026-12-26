import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.zip.*;

public class Main {
    private static final String GREEN = "\033[32;1m";
    private static final String RED = "\033[31;1m";
    private static final String RESET = "\033[0m";

    private final String mode;
    private final int androidVersion;
    private final int apiLevel;
    private final int smaliApiLevel;

    private final Path baseDir;
    private final Path inputDir;
    private final Path fpsDir;
    private final Path outputDir;
    private Path workDir;

    private final String reportName;
    private final List<String> targetJars;
    private final Map<String, String> unpackDirs = new LinkedHashMap<>();

    private final List<Map<String, String>> patchedFiles = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, String>> skippedFiles = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Set<String>> dirtyDexByJar = new ConcurrentHashMap<>();

    public Main(String mode, int androidVersion, Path baseDir) {
        this.mode = mode;
        this.androidVersion = androidVersion;
        this.baseDir = baseDir;
        this.inputDir = baseDir.resolve("input");
        this.fpsDir = baseDir.resolve("fps");
        this.outputDir = baseDir.resolve("output");

        this.apiLevel = parseEnvInt("DSV_A16_ANDROID_API", parseEnvInt("DSV_ANDROID_API", 36));
        this.smaliApiLevel = parseEnvInt("DSV_A16_SMALI_API", parseEnvInt("DSV_SMALI_API", 33));

        switch (mode) {
            case "sysfix":
                this.reportName = "sysfix_report.json";
                this.targetJars = Collections.singletonList("services.jar");
                break;
            case "fpsprops":
                this.reportName = "unlock_fps_report.json";
                this.targetJars = Collections.singletonList("framework.jar");
                break;
            case "devicelevel":
                this.reportName = "devicelevel_report.json";
                this.targetJars = Collections.singletonList("MiuiBooster.jar");
                break;
            case "oneplus_clock":
                this.reportName = "oneplus_clock_report.json";
                this.targetJars = Collections.singletonList("MiuiSystemUI.apk");
                break;
            case "fcm_fix":
                this.reportName = "fcm_delay_fix_report.json";
                this.targetJars = Arrays.asList("miui-services.jar", "PowerKeeper.apk");
                break;
            default:
                this.reportName = "dsv_a16_report.json";
                this.targetJars = Arrays.asList("framework.jar", "services.jar", "miui-services.jar");
                break;
        }

        unpackDirs.put("framework.jar", "framework_unpacked");
        unpackDirs.put("services.jar", "services_unpacked");
        unpackDirs.put("miui-services.jar", "miui_services_unpacked");
        unpackDirs.put("MiuiBooster.jar", "miui_booster_unpacked");
        unpackDirs.put("MiuiSystemUI.apk", "miui_systemui_unpacked");
        unpackDirs.put("PowerKeeper.apk", "powerkeeper_unpacked");
    }

    private static int parseEnvInt(String key, int defVal) {
        String v = System.getenv(key);
        if (v != null && !v.trim().isEmpty()) {
            try {
                return Integer.parseInt(v.trim());
            } catch (NumberFormatException ignored) {}
        }
        return defVal;
    }

    private static String tagOk(String label) {
        return GREEN + "[" + label + "]" + RESET;
    }

    private static String tagErr(String label) {
        return RED + "[" + label + "]" + RESET;
    }

    public boolean initDirs() {
        try {
            Files.createDirectories(inputDir);
            Files.createDirectories(fpsDir);
            Files.createDirectories(outputDir);
            workDir = baseDir.resolve("work_" + mode + "_" + System.currentTimeMillis());
            Files.createDirectories(workDir);
            return true;
        } catch (IOException e) {
            System.out.println(tagErr("ERRO") + " Falha ao criar diretorios em " + baseDir + ": " + e.getMessage());
            return false;
        }
    }

    public boolean checkTools() {
        if ("fpsprops".equals(mode)) {
            if (findFpsSmali() == null) {
                System.out.println(tagErr("ERRO") + " Phone_GamesPropsUtils.smali nao encontrado em " + fpsDir + ", " + baseDir + " ou embutido no patcher.dex");
                return false;
            }
        }
        return true;
    }

    private Path findFpsSmali() {
        List<Path> candidates = Arrays.asList(
            fpsDir.resolve("Phone_GamesPropsUtils.smali"),
            baseDir.resolve("Phone_GamesPropsUtils.smali"),
            inputDir.resolve("Phone_GamesPropsUtils.smali")
        );
        for (Path c : candidates) {
            if (Files.isRegularFile(c)) return c;
        }
        if (Files.isDirectory(fpsDir)) {
            try {
                List<Path> found = findFilesByExt(fpsDir, ".smali");
                if (!found.isEmpty()) return found.get(0);
            } catch (IOException ignored) {}
        }
        try (InputStream is = Main.class.getResourceAsStream("/assets/fps/Phone_GamesPropsUtils.smali")) {
            if (is != null) {
                Path extracted = workDir.resolve("Phone_GamesPropsUtils.smali");
                Files.copy(is, extracted, StandardCopyOption.REPLACE_EXISTING);
                return extracted;
            }
        } catch (IOException ignored) {}
        return null;
    }

    private void prepareInputJars() {
        for (String jar : targetJars) {
            List<Path> candidates = Arrays.asList(
                inputDir.resolve(jar),
                baseDir.resolve(jar)
            );
            Path dstWork = workDir.resolve(jar);
            for (Path src : candidates) {
                if (Files.isRegularFile(src)) {
                    try {
                        Files.copy(src, dstWork, StandardCopyOption.REPLACE_EXISTING);
                        System.out.println("  -> Origem de " + jar + ": " + src);
                        break;
                    } catch (IOException e) {
                        System.out.println(tagErr("ERRO") + " Falha ao copiar " + src + ": " + e.getMessage());
                    }
                }
            }
        }
    }

    public List<String> checkTargetFiles() {
        System.out.println("Pasta de entrada: " + inputDir);
        System.out.println("Pasta de destino: " + outputDir + "\n");

        prepareInputJars();
        List<String> existing = new ArrayList<>();
        for (String jar : targetJars) {
            if (Files.exists(workDir.resolve(jar))) {
                existing.add(jar);
                System.out.println(tagOk("OK") + " " + jar + " pronto");
            } else {
                System.out.println(tagErr("FALTA") + " " + jar + " nao encontrado. Coloque em " + inputDir.resolve(jar) + " ou " + baseDir.resolve(jar) + ".");
            }
        }
        if (existing.isEmpty()) {
            System.out.println(tagErr("ERRO") + " Nenhum arquivo necessario encontrado para executar esta opcao.");
        }
        return existing;
    }

    public boolean unpackJar(String jarFile) {
        Path jarPath = workDir.resolve(jarFile);
        Path outDir = workDir.resolve(unpackDirs.get(jarFile));
        System.out.println("\nExtraindo " + jarFile + "...");

        try {
            deleteRecursively(outDir);
            Files.createDirectories(outDir);

            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(jarPath)))) {
                ZipEntry entry;
                byte[] buffer = new byte[65536];
                while ((entry = zis.getNextEntry()) != null) {
                    Path target = outDir.resolve(entry.getName()).normalize();
                    if (!target.startsWith(outDir)) {
                        throw new IOException("Entrada ZIP invalida: " + entry.getName());
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(target);
                    } else {
                        if (target.getParent() != null) Files.createDirectories(target.getParent());
                        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(target))) {
                            int len;
                            while ((len = zis.read(buffer)) > 0) {
                                os.write(buffer, 0, len);
                            }
                        }
                    }
                    zis.closeEntry();
                }
            }
            System.out.println(tagOk("OK") + " " + jarFile + " extraido em " + outDir.getFileName());
            return unpackDexFiles(outDir, jarFile);
        } catch (Exception e) {
            System.out.println(tagErr("ERRO") + " Falha ao extrair " + jarFile + ": " + e.getMessage());
            return false;
        }
    }

    private void markDirtySmaliDir(Path smaliDir) {
        if (smaliDir == null) return;
        Path parent = smaliDir.getParent();
        if (parent == null) return;
        dirtyDexByJar.computeIfAbsent(parent.getFileName().toString(), k -> ConcurrentHashMap.newKeySet())
            .add(smaliDir.getFileName().toString());
    }

    private void markDirtyForFile(Path smaliFile) {
        if (smaliFile == null) return;
        Path cur = smaliFile;
        while (cur != null && cur.getParent() != null) {
            String name = cur.getFileName().toString();
            if (name.startsWith("smali_classes")) {
                markDirtySmaliDir(cur);
                return;
            }
            cur = cur.getParent();
        }
    }

    private Set<String> getTargetDescriptorsForJar(String jarFile) {
        Set<String> targets = new HashSet<>();
        if ("fcm_fix".equals(mode)) {
            if ("miui-services.jar".equals(jarFile)) {
                targets.add("Lcom/android/server/am/BroadcastQueueModernStubImpl;");
                targets.add("Lcom/android/server/am/ProcessManagerService;");
                targets.add("Lcom/miui/server/process/ProcessSceneCleaner;");
                targets.add("Lcom/miui/server/greeze/PolicyManagerConfig;");
            } else if ("PowerKeeper.apk".equals(jarFile)) {
                targets.add("Lmiui/powerkeeper/GmsObserver;");
                targets.add("Lcom/miui/powerkeeper/net/NetdExecutor;");
                targets.add("Lcom/miui/powerkeeper/sleep/PhoneSleepModeController;");
                targets.add("Lcom/miui/powerkeeper/sleep/PadSleepModeController;");
            }
        } else if ("oneplus_clock".equals(mode) && "MiuiSystemUI.apk".equals(jarFile)) {
            targets.add("Lcom/android/systemui/statusbar/views/MiuiClock;");
        } else if ("devicelevel".equals(mode) && "MiuiBooster.jar".equals(jarFile)) {
            targets.add("Lcom/miui/performance/DeviceLevelUtils;");
        } else if ("sysfix".equals(mode) && "services.jar".equals(jarFile)) {
            targets.add("Lcom/android/server/wm/ActivityTaskManagerService$LocalService;");
        } else if ("fpsprops".equals(mode) && "framework.jar".equals(jarFile)) {
            targets.add("Landroid/app/ActivityThread;");
        }
        return targets;
    }

    private boolean dexContainsAnyDescriptor(Path dexFile, Set<String> descriptors) {
        if (descriptors == null || descriptors.isEmpty()) return true;
        try {
            byte[] data = Files.readAllBytes(dexFile);
            if (data.length < 112) return true;
            int stringIdsSize = readIntLE(data, 56);
            int stringIdsOff = readIntLE(data, 60);
            if (stringIdsSize <= 0 || stringIdsOff <= 0 || stringIdsOff + stringIdsSize * 4L > data.length) {
                return true;
            }
            for (int i = 0; i < stringIdsSize; i++) {
                int strDataOff = readIntLE(data, stringIdsOff + i * 4);
                if (strDataOff <= 0 || strDataOff >= data.length) continue;
                int p = countUleb128Bytes(data, strDataOff);
                int end = strDataOff + p;
                while (end < data.length && data[end] != 0) end++;
                String s = new String(data, strDataOff + p, end - (strDataOff + p), StandardCharsets.UTF_8);
                if (descriptors.contains(s)) return true;
            }
            return false;
        } catch (Exception ignored) {
            return true;
        }
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private static int countUleb128Bytes(byte[] b, int off) {
        int count = 0;
        while (off < b.length) {
            count++;
            if ((b[off++] & 0x80) == 0) break;
        }
        return count;
    }

    private boolean unpackDexFiles(Path jarDir, String jarName) throws IOException {
        List<Path> dexFiles = findFilesByExt(jarDir, ".dex");
        dexFiles.sort((a, b) -> {
            String na = a.getFileName().toString();
            String nb = b.getFileName().toString();
            int pa = "classes.dex".equals(na) ? 0 : 1;
            int pb = "classes.dex".equals(nb) ? 0 : 1;
            if (pa != pb) return Integer.compare(pa, pb);
            return na.compareTo(nb);
        });

        if (dexFiles.isEmpty()) {
            System.out.println("[INFO] Sem arquivos DEX em " + jarName);
            return true;
        }

        Set<String> targetDescriptors = getTargetDescriptorsForJar(jarName);
        List<Path> dexToUnpack = new ArrayList<>();
        for (Path dexFile : dexFiles) {
            String fileName = dexFile.getFileName().toString();
            if ("classes.dex".equals(fileName) || targetDescriptors.isEmpty() || dexContainsAnyDescriptor(dexFile, targetDescriptors)) {
                dexToUnpack.add(dexFile);
            } else {
                System.out.println("  " + tagErr("SKIP") + " " + fileName + " (sem classes alvo para " + mode + ")");
            }
        }

        int threads = Math.min(3, Math.max(1, dexToUnpack.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<String>> futures = new ArrayList<>();

        for (Path dexFile : dexToUnpack) {
            futures.add(pool.submit(() -> {
                String fileName = dexFile.getFileName().toString();
                String dexName = fileName.substring(0, fileName.lastIndexOf('.'));
                Path smaliDir = jarDir.resolve("smali_" + dexName);
                deleteRecursively(smaliDir);
                Files.createDirectories(smaliDir);

                boolean ok = runBaksmali(dexFile, smaliDir);
                if (ok) {
                    return "  " + tagOk("OK") + " " + fileName + " -> " + smaliDir.getFileName();
                } else {
                    return "  " + tagErr("ERRO") + " Falha no baksmali em " + fileName;
                }
            }));
        }

        pool.shutdown();
        boolean allOk = true;
        for (Future<String> f : futures) {
            try {
                String line = f.get();
                System.out.println(line);
                if (line.contains("Falha no baksmali")) {
                    allOk = false;
                }
            } catch (Exception e) {
                allOk = false;
                System.out.println("  " + tagErr("ERRO") + " Excecao na decompilacao paralela: " + e.getMessage());
            }
        }
        return allOk;
    }

    private boolean runBaksmali(Path dexPath, Path smaliDir) {
        try {
            org.jf.baksmali.Main.main(new String[]{
                "d",
                dexPath.toAbsolutePath().toString(),
                "-o",
                smaliDir.toAbsolutePath().toString()
            });
            return true;
        } catch (Throwable t) {
            t.printStackTrace();
            return false;
        }
    }

    private boolean runSmali(Path smaliDir, Path outDex) {
        try {
            org.jf.smali.Main.main(new String[]{
                "a",
                smaliDir.toAbsolutePath().toString(),
                "-o",
                outDex.toAbsolutePath().toString(),
                "--api",
                String.valueOf(smaliApiLevel)
            });
            return Files.exists(outDex);
        } catch (Throwable t) {
            t.printStackTrace();
            return false;
        }
    }

    private void recordPatch(Path smaliFile, String label, String detail) {
        markDirtyForFile(smaliFile);
        recordPatch(label, detail);
    }

    private void recordPatch(String label, String detail) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("target", label);
        item.put("detail", detail);
        patchedFiles.add(item);
        System.out.println("  " + tagOk("PATCH") + " " + label + " (" + detail + ")");
    }

    private void recordSkip(String label, String reason) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("target", label);
        item.put("reason", reason);
        skippedFiles.add(item);
        System.out.println("  " + tagErr("SKIP") + " " + label + ": " + reason);
    }

    private List<Path> listSmaliDirs(Path unpackedRoot) {
        if (!Files.isDirectory(unpackedRoot)) return Collections.emptyList();
        List<Path> list = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(unpackedRoot)) {
            for (Path p : ds) {
                if (Files.isDirectory(p) && p.getFileName().toString().startsWith("smali_classes")) {
                    list.add(p);
                }
            }
        } catch (IOException ignored) {}
        list.sort((a, b) -> {
            String na = a.getFileName().toString();
            String nb = b.getFileName().toString();
            int pa = "smali_classes".equals(na) ? 0 : 1;
            int pb = "smali_classes".equals(nb) ? 0 : 1;
            if (pa != pb) return Integer.compare(pa, pb);
            return na.compareTo(nb);
        });
        return list;
    }

    private void applyDeviceLevelPatch() throws IOException {
        Path mb = workDir.resolve("miui_booster_unpacked");
        if (!Files.isDirectory(mb)) {
            recordSkip("DeviceLevelUtils.smali", "miui_booster_unpacked nao encontrado");
            return;
        }
        List<Path> targets = findFilesByName(mb, "DeviceLevelUtils.smali");
        if (targets.isEmpty()) {
            recordSkip("DeviceLevelUtils.smali", "nao encontrado em MiuiBooster.jar");
            return;
        }
        String replacementBlock =
            ".method public initDeviceLevel()V\n" +
            "    .registers 2\n\n" +
            "    const-string v0, \"v:1,c:3,g:3\"\n\n" +
            "    invoke-direct {p0, v0}, Lcom/miui/performance/DeviceLevelUtils;->parseDeviceLevelList(Ljava/lang/String;)V\n\n" +
            "    return-void\n" +
            ".end method";
        Pattern methodPattern = Pattern.compile(
            "^[ \\t]*\\.method[^\\r\\n]*\\binitDeviceLevel\\(\\)V\\b[^\\r\\n]*\\r?\\n.*?^[ \\t]*\\.end method\\b[^\\r\\n]*",
            Pattern.MULTILINE | Pattern.DOTALL
        );
        for (Path tgt : targets) {
            String content = readUtf8(tgt);
            Matcher m = methodPattern.matcher(content);
            int count = 0;
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                count++;
                m.appendReplacement(sb, Matcher.quoteReplacement(replacementBlock));
            }
            m.appendTail(sb);
            if (count > 0) {
                writeUtf8(tgt, sb.toString());
                recordPatch(tgt, tgt.getFileName().toString(), "initDeviceLevel()V substituido (" + count + ")");
            } else {
                recordSkip(tgt.getFileName().toString(), "metodo initDeviceLevel()V nao encontrado");
            }
        }
    }

    private void applyFcmDelayFix() throws IOException {
        Path miuiDir = workDir.resolve("miui_services_unpacked");
        if (Files.isDirectory(miuiDir)) {
            for (String clsName : Arrays.asList("BroadcastQueueModernStubImpl.smali", "ProcessManagerService.smali", "ProcessSceneCleaner.smali")) {
                List<Path> targets = findFilesByName(miuiDir, clsName);
                if (targets.isEmpty()) {
                    recordSkip(clsName, "nao encontrado em miui-services.jar");
                } else {
                    for (Path tgt : targets) {
                        String content = readUtf8(tgt);
                        Matcher m = Pattern.compile("sget-boolean ([vp]\\d+), Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z").matcher(content);
                        int count = 0;
                        StringBuffer sb = new StringBuffer();
                        while (m.find()) {
                            count++;
                            m.appendReplacement(sb, Matcher.quoteReplacement("const/4 " + m.group(1) + ", 0x1"));
                        }
                        m.appendTail(sb);
                        if (count > 0) {
                            writeUtf8(tgt, sb.toString());
                            recordPatch(tgt, clsName, count + " x IS_INTERNATIONAL_BUILD -> true");
                        } else {
                            recordSkip(clsName, "IS_INTERNATIONAL_BUILD nao encontrado");
                        }
                    }
                }
            }
        }
        Path pkDir = workDir.resolve(unpackDirs.get("PowerKeeper.apk"));
        if (!Files.isDirectory(pkDir)) {
            recordSkip("PowerKeeper.apk", "diretorio descompactado nao encontrado");
            return;
        }
        List<Path> gmsTargets = findFilesByName(pkDir, "GmsObserver.smali");
        if (gmsTargets.isEmpty()) {
            recordSkip("GmsObserver.smali", "nao encontrado em PowerKeeper.apk");
        } else {
            for (Path tgt : gmsTargets) {
                if (injectAfterLocalsSimple(tgt, ".method private onGoogleReachabilityChanged(Z)V", "const/4 p1, 0x1")) {
                    recordPatch(tgt, "GmsObserver.smali", "onGoogleReachabilityChanged -> true");
                } else {
                    recordSkip("GmsObserver.smali", "metodo nao encontrado ou ja aplicado");
                }
            }
        }
        List<Path> netdTargets = findFilesByName(pkDir, "NetdExecutor.smali");
        if (netdTargets.isEmpty()) {
            recordSkip("NetdExecutor.smali", "nao encontrado em PowerKeeper.apk");
        } else {
            for (Path tgt : netdTargets) {
                int c = 0;
                if (injectAfterLocalsSimple(tgt, ".method public static declared-synchronized enableFirewallStandbyChain()V", "return-void")) c++;
                if (injectAfterLocalsSimple(tgt, ".method public static declared-synchronized setGmsDnsBlockerState(IZ)V", "return-void")) c++;
                if (c > 0) {
                    recordPatch(tgt, "NetdExecutor.smali", c + " bloqueio(s) de rede neutralizado(s)");
                } else {
                    recordSkip("NetdExecutor.smali", "metodos nao encontrados ou ja aplicados");
                }
            }
        }
    }

    private boolean injectAfterLocalsSimple(Path file, String methodSig, String insn) throws IOException {
        String content = readUtf8(file);
        int idx = content.indexOf(methodSig);
        if (idx < 0) return false;
        int endIdx = content.indexOf(".end method", idx);
        if (endIdx < 0) return false;
        String block = content.substring(idx, endIdx);
        if (block.contains(insn)) return false;
        Matcher m = Pattern.compile("([ \\t]*\\.locals \\d+\\r?\\n)").matcher(block);
        if (!m.find()) return false;
        String injected = block.substring(0, m.end()) + "    " + insn + "\n" + block.substring(m.end());
        writeUtf8(file, content.substring(0, idx) + injected + content.substring(endIdx));
        return true;
    }

    public void applySelectedPatch() throws IOException {
        if ("devicelevel".equals(mode)) applyDeviceLevelPatch();
        else if ("fcm_fix".equals(mode)) applyFcmDelayFix();
        writeUtf8(outputDir.resolve(reportName), buildJsonReport());
    }

    public boolean repackAllClasses() {
        boolean allOk = true;
        System.out.println("\nRecompilando classes DEX (Android " + androidVersion + ")");
        for (Map.Entry<String, String> entry : unpackDirs.entrySet()) {
            String jarName = entry.getKey();
            if (!targetJars.contains(jarName)) continue;

            Path dir = workDir.resolve(entry.getValue());
            List<Path> smaliDirs = listSmaliDirs(dir);
            if (smaliDirs.isEmpty()) continue;

            Set<String> dirty = dirtyDexByJar.getOrDefault(entry.getValue(), Collections.emptySet());
            List<Path> dirtyDirs = new ArrayList<>();
            for (Path smaliDir : smaliDirs) {
                if (dirty.contains(smaliDir.getFileName().toString())) {
                    dirtyDirs.add(smaliDir);
                } else {
                    deleteRecursively(smaliDir);
                }
            }
            if (dirtyDirs.isEmpty()) {
                System.out.println("  " + tagOk("OK") + " " + jarName + ": sem classes alteradas (recompilacao DEX ignorada)");
                continue;
            }
            System.out.println("\n  Recompilando DEX alterados de " + jarName + " (" + dirtyDirs.size() + ")...");
            boolean hasError = false;
            int poolSize = Math.min(3, dirtyDirs.size());
            ExecutorService pool = Executors.newFixedThreadPool(poolSize);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (Path smaliDir : dirtyDirs) {
                futures.add(pool.submit(() -> {
                    String outName = smaliDir.getFileName().toString().replaceFirst("^smali_", "") + ".dex";
                    Path outDex = smaliDir.getParent().resolve(outName);
                    boolean ok = runSmali(smaliDir, outDex);
                    if (ok) {
                        deleteRecursively(smaliDir);
                        System.out.println("    " + tagOk("OK") + " " + jarName + ": " + outName + " compilado");
                        return true;
                    } else {
                        System.out.println("    " + tagErr("ERRO") + " " + jarName + ": erro em " + smaliDir.getFileName());
                        return false;
                    }
                }));
            }
            pool.shutdown();
            for (Future<Boolean> f : futures) {
                try {
                    if (!f.get()) {
                        hasError = true;
                        allOk = false;
                    }
                } catch (Exception e) {
                    hasError = true;
                    allOk = false;
                }
            }
        }
        return allOk;
    }

    public void repackAllJarFiles() throws IOException {
        for (Map.Entry<String, String> entry : unpackDirs.entrySet()) {
            String jarName = entry.getKey();
            if (!targetJars.contains(jarName)) continue;
            Path dirPath = workDir.resolve(entry.getValue());
            if (!Files.isDirectory(dirPath)) continue;
            Path finalOut = outputDir.resolve(jarName);
            try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(finalOut)))) {
                Files.walkFileTree(dirPath, new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        String rel = dirPath.relativize(file).toString().replace('\\', '/');
                        ZipEntry ze = new ZipEntry(rel);
                        if ("resources.arsc".equals(rel)) {
                            writeStoredStreamEntry(zos, file, ze);
                        } else {
                            zos.putNextEntry(ze);
                            try (InputStream is = new BufferedInputStream(Files.newInputStream(file))) {
                                byte[] buf = new byte[65536];
                                int n;
                                while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
                            }
                            zos.closeEntry();
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            deleteRecursively(dirPath);
        }
    }

    private static void writeStoredStreamEntry(ZipOutputStream zos, Path file, ZipEntry ze) throws IOException {
        long size = Files.size(file);
        CRC32 crc = new CRC32();
        byte[] buf = new byte[65536];
        try (InputStream is = new BufferedInputStream(Files.newInputStream(file))) {
            int n;
            while ((n = is.read(buf)) > 0) crc.update(buf, 0, n);
        }
        ze.setMethod(ZipEntry.STORED);
        ze.setSize(size);
        ze.setCompressedSize(size);
        ze.setCrc(crc.getValue());
        zos.putNextEntry(ze);
        try (InputStream is = new BufferedInputStream(Files.newInputStream(file))) {
            int n;
            while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
        }
        zos.closeEntry();
    }

    public void cleanup() {
        if (workDir != null) deleteRecursively(workDir);
    }

    private String buildJsonReport() {
        return "{\"mode\":\"" + mode + "\",\"patched\":" + patchedFiles.size() + ",\"skipped\":" + skippedFiles.size() + "}";
    }

    private static String readUtf8(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private static void writeUtf8(Path p, String content) throws IOException {
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    private static List<Path> findFilesByName(Path root, String exactName) {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(root)) return result;
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (exactName.equals(file.getFileName().toString())) result.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {}
        return result;
    }

    private static List<Path> findFilesByExt(Path root, String ext) throws IOException {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(root)) return result;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.getFileName().toString().endsWith(ext)) result.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }

    private static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) return;
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {}
    }

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "dsv16";
        Path basePath = Paths.get(args.length > 1 ? args[1] : "/data/local/UnpackerDSV_MOD");
        Main app = new Main(mode, 16, basePath);
        try {
            if (!app.initDirs() || !app.checkTools()) System.exit(1);
            List<String> existing = app.checkTargetFiles();
            if (!existing.isEmpty()) {
                for (String jar : existing) app.unpackJar(jar);
                app.applySelectedPatch();
                if (app.repackAllClasses()) app.repackAllJarFiles();
            }
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        } finally {
            app.cleanup();
        }
    }
}
