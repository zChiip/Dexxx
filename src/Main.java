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


    private void markDirtySmaliDir(Path smaliDir) {
        if (smaliDir == null) return;
        Path parent = smaliDir.getParent();
        if (parent == null) return;
        String jarKey = parent.getFileName().toString();
        String dirName = smaliDir.getFileName().toString();
        dirtyDexByJar.computeIfAbsent(jarKey, k -> ConcurrentHashMap.newKeySet()).add(dirName);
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
                if (descriptors.contains(s)) {
                    return true;
                }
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

    // ==================== PATCH 17: DEVICE LEVEL ====================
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
            "    .line 130\n" +
            "    invoke-direct {p0, v0}, Lcom/miui/performance/DeviceLevelUtils;->parseDeviceLevelList(Ljava/lang/String;)V\n\n" +
            "    .line 140\n" +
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
                recordPatch(tgt, tgt.getFileName().toString(), "initDeviceLevel()V substituido (" + count + " ocorrencia(s))");
            } else {
                recordSkip(tgt.getFileName().toString(), "metodo initDeviceLevel()V nao encontrado");
            }
        }
    }

    // ==================== PATCH 18: ONEPLUS CLOCK ====================
    private void applyOneplusClockPatch() throws IOException {
        Path sysui = workDir.resolve("miui_systemui_unpacked");
        if (!Files.isDirectory(sysui)) {
            recordSkip("MiuiClock.smali", "miui_systemui_unpacked nao encontrado");
            return;
        }
        List<Path> targets = findFilesByName(sysui, "MiuiClock.smali");
        if (targets.isEmpty()) {
            recordSkip("MiuiClock.smali", "nao encontrado em MiuiSystemUI.apk");
            return;
        }

        String applyRedHourOneBlock =
            ".method public final applyRedHourOne()V\n" +
            "    .registers 10\n\n" +
            "    invoke-virtual {p0}, Landroid/widget/TextView;->getText()Ljava/lang/CharSequence;\n" +
            "    move-result-object v0\n\n" +
            "    if-eqz v0, :cond_return\n\n" +
            "    invoke-interface {v0}, Ljava/lang/CharSequence;->toString()Ljava/lang/String;\n" +
            "    move-result-object v1\n\n" +
            "    const-string v2, \":\"\n" +
            "    invoke-virtual {v1, v2}, Ljava/lang/String;->indexOf(Ljava/lang/String;)I\n" +
            "    move-result v2\n\n" +
            "    if-lez v2, :cond_return\n\n" +
            "    const-string v5, \" \"\n" +
            "    invoke-virtual {v1, v5, v2}, Ljava/lang/String;->lastIndexOf(Ljava/lang/String;I)I\n" +
            "    move-result v5\n\n" +
            "    add-int/lit8 v3, v5, 0x1\n\n" +
            "    if-ge v3, v2, :cond_return\n\n" +
            "    invoke-virtual {v1, v3}, Ljava/lang/String;->charAt(I)C\n" +
            "    move-result v6\n\n" +
            "    const/16 v8, 0x30\n" +
            "    if-lt v6, v8, :cond_return\n\n" +
            "    const/16 v8, 0x39\n" +
            "    if-gt v6, v8, :cond_return\n\n" +
            "    new-instance v4, Landroid/text/SpannableString;\n" +
            "    invoke-direct {v4, v1}, Landroid/text/SpannableString;-><init>(Ljava/lang/CharSequence;)V\n\n" +
            "    new-instance v7, Landroid/text/style/ForegroundColorSpan;\n" +
            "    const v8, -0x10000\n" +
            "    invoke-direct {v7, v8}, Landroid/text/style/ForegroundColorSpan;-><init>(I)V\n\n" +
            "    add-int/lit8 v8, v3, 0x1\n" +
            "    const/16 v6, 0x21\n\n" +
            "    invoke-interface {v4, v7, v3, v8, v6}, Landroid/text/Spannable;->setSpan(Ljava/lang/Object;III)V\n\n" +
            "    invoke-virtual {p0, v4}, Landroid/widget/TextView;->setText(Ljava/lang/CharSequence;)V\n\n" +
            "    :cond_return\n" +
            "    return-void\n" +
            ".end method";

        String invokeLine = "    invoke-virtual {p0}, Lcom/android/systemui/statusbar/views/MiuiClock;->applyRedHourOne()V";

        for (Path tgt : targets) {
            String content = readUtf8(tgt);
            boolean modified = false;
            List<String> details = new ArrayList<>();

            if (!content.contains(".method public final applyRedHourOne()V")) {
                content = content.replaceFirst("\\s+$", "") + "\n\n" + applyRedHourOneBlock + "\n";
                modified = true;
                details.add("applyRedHourOne() adicionado");
            }

            Pattern utPattern = Pattern.compile(
                "(^[ \\t]*\\.method public final updateTime\\(\\)V\\b[^\\r\\n]*\\r?\\n)(.*?)(^[ \\t]*\\.end method\\b)",
                Pattern.MULTILINE | Pattern.DOTALL
            );
            Matcher utMatch = utPattern.matcher(content);
            if (utMatch.find()) {
                InjectResult ir = injectInMethodBody(utMatch.group(2), invokeLine);
                if (ir.added > 0) {
                    content = content.substring(0, utMatch.start(2)) + ir.body + content.substring(utMatch.end(2));
                    modified = true;
                    details.add("updateTime() atualizado (" + ir.added + ")");
                }
            }

            Pattern tintPattern = Pattern.compile(
                "(^[ \\t]*\\.method[^\\r\\n]*updateLightDarkTint\\$2\\b[^\\r\\n]*\\r?\\n)(.*?)(^[ \\t]*\\.end method\\b)",
                Pattern.MULTILINE | Pattern.DOTALL
            );
            Matcher tintMatch = tintPattern.matcher(content);
            if (tintMatch.find()) {
                InjectResult ir = injectInMethodBody(tintMatch.group(2), invokeLine);
                if (ir.added > 0) {
                    content = content.substring(0, tintMatch.start(2)) + ir.body + content.substring(tintMatch.end(2));
                    modified = true;
                    details.add("updateLightDarkTint$2() atualizado (" + ir.added + ")");
                }
            }

            if (modified) {
                writeUtf8(tgt, content);
                recordPatch(tgt, tgt.getFileName().toString(), String.join(", ", details));
            } else {
                recordSkip(tgt.getFileName().toString(), "blocos alvo nao encontrados em MiuiClock.smali");
            }
        }
    }

    private static class InjectResult {
        String body;
        int added;
        InjectResult(String b, int a) { body = b; added = a; }
    }

    private InjectResult injectInMethodBody(String body, String invokeLine) {
        body = body.replaceAll("\\r?\\n[ \\t]*invoke-virtual \\{p0\\}, Lcom/android/systemui/statusbar/views/MiuiClock;->applyRedHourOne\\(\\)V\\r?\\n", "\n");
        List<String> lines = splitLinesKeepEnding(body);
        List<String> out = new ArrayList<>();
        int added = 0;
        for (String ln : lines) {
            if ("return-void".equals(ln.trim())) {
                String prevNonEmpty = "";
                for (int p = out.size() - 1; p >= 0; p--) {
                    if (!out.get(p).trim().isEmpty()) {
                        prevNonEmpty = out.get(p).trim();
                        break;
                    }
                }
                if (!prevNonEmpty.equals(invokeLine.trim())) {
                    out.add(invokeLine + "\n\n");
                    added++;
                }
            }
            out.add(ln);
        }
        return new InjectResult(String.join("", out), added);
    }

    // ==================== PATCH 16: FPS PROPS ====================
    private void applyFpsPropsPatch() throws IOException {
        Path fw = workDir.resolve("framework_unpacked");
        if (!Files.isDirectory(fw)) {
            recordSkip("framework.jar", "framework_unpacked nao encontrado");
            return;
        }

        Path srcSmali = findFpsSmali();
        if (srcSmali == null) {
            recordSkip("Phone_GamesPropsUtils.smali", "arquivo fonte nao encontrado");
            return;
        }

        List<Path> existingSmali = listSmaliDirs(fw);
        Path targetSmaliRoot = fw.resolve("smali_classes6");
        if (!Files.exists(targetSmaliRoot)) {
            if (!existingSmali.isEmpty()) {
                targetSmaliRoot = existingSmali.get(existingSmali.size() - 1);
            } else {
                Files.createDirectories(targetSmaliRoot);
            }
        }

        Path destDir = targetSmaliRoot.resolve("com/android/internal/util/bg");
        Files.createDirectories(destDir);
        Path destSmali = destDir.resolve("GamesPropsUtils.smali");

        String content = readUtf8(srcSmali).replace(
            "Lcom/android/internal/util/bg/Phone_GamesPropsUtils;",
            "Lcom/android/internal/util/bg/GamesPropsUtils;"
        );
        writeUtf8(destSmali, content);
        recordPatch(
            destSmali,
            "GamesPropsUtils.smali",
            "importado de " + srcSmali.getFileName() + " para " + targetSmaliRoot.getFileName() + "/com/android/internal/util/bg/"
        );

        List<Path> activityThreads = findFilesByName(fw, "ActivityThread.smali");
        if (activityThreads.isEmpty()) {
            recordSkip("ActivityThread.smali", "nao encontrado em framework_unpacked");
            return;
        }

        String createCtxLine = "invoke-static {v1, v0}, Landroid/app/ContextImpl;->createAppContext(Landroid/app/ActivityThread;Landroid/app/LoadedApk;)Landroid/app/ContextImpl;";

        for (Path at : activityThreads) {
            List<String> lines = splitLinesKeepEnding(readUtf8(at));
            List<String> out = new ArrayList<>();
            int changed = 0;
            int i = 0;

            while (i < lines.size()) {
                String line = lines.get(i);
                out.add(line);

                if (createCtxLine.equals(line.trim())) {
                    int j = i + 1;
                    List<String> blanks = new ArrayList<>();
                    while (j < lines.size() && lines.get(j).trim().isEmpty()) {
                        blanks.add(lines.get(j));
                        j++;
                    }
                    if (j < lines.size() && lines.get(j).trim().startsWith("move-result-object ")) {
                        String[] parts = lines.get(j).trim().split("\\s+");
                        String reg = parts[parts.length - 1];
                        String setPropsLine = "invoke-static {" + reg + "}, Lcom/android/internal/util/bg/GamesPropsUtils;->setProps(Landroid/content/Context;)V";
                        out.addAll(blanks);
                        out.add(lines.get(j));

                        int k = j + 1;
                        while (k < lines.size() && lines.get(k).trim().isEmpty()) {
                            k++;
                        }
                        boolean alreadyPresent = k < lines.size() && lines.get(k).trim().equals(setPropsLine);
                        if (!alreadyPresent) {
                            out.add("\n");
                            out.add("    " + setPropsLine + "\n");
                            changed++;
                        }
                        i = j + 1;
                        continue;
                    }
                }
                i++;
            }

            if (changed > 0) {
                writeUtf8(at, String.join("", out));
                recordPatch(at, at.getFileName().toString(), "GamesPropsUtils.setProps injetado (" + changed + " ocorrencia(s))");
            } else {
                recordSkip(at.getFileName().toString(), "sequencia createAppContext + move-result-object nao encontrada");
            }
        }
    }

    // ==================== PATCH 15: ANDROID SYSTEM FIX ====================
    private void applyAndroidSystemFix() throws IOException {
        Path sv = workDir.resolve("services_unpacked");
        if (!Files.isDirectory(sv)) {
            recordSkip("ActivityTaskManagerService$LocalService.smali", "services_unpacked nao encontrado");
            return;
        }
        List<Path> targets = findFilesByName(sv, "ActivityTaskManagerService$LocalService.smali");
        if (targets.isEmpty()) {
            recordSkip("ActivityTaskManagerService$LocalService.smali", "nao encontrado em services.jar");
            return;
        }

        String targetCall = "Landroid/os/Build;->isBuildConsistent()Z";

        for (Path tgt : targets) {
            List<String> lines = splitLinesKeepEnding(readUtf8(tgt));
            List<String> out = new ArrayList<>();
            int changed = 0;
            int i = 0;

            while (i < lines.size()) {
                String line = lines.get(i);
                out.add(line);

                if (line.trim().contains(targetCall)) {
                    int j = i + 1;
                    while (j < lines.size() && lines.get(j).trim().isEmpty()) {
                        out.add(lines.get(j));
                        j++;
                    }
                    if (j < lines.size()) {
                        String moveLine = lines.get(j);
                        String moveStripped = moveLine.trim();
                        if (moveStripped.startsWith("move-result")) {
                            String[] parts = moveStripped.split("\\s+");
                            String reg = parts.length >= 2 ? parts[1] : "v2";
                            out.add(moveLine);

                            int k = j + 1;
                            String nextNonEmpty = null;
                            while (k < lines.size()) {
                                if (!lines.get(k).trim().isEmpty()) {
                                    nextNonEmpty = lines.get(k).trim();
                                    break;
                                }
                                k++;
                            }
                            String expectedConst = "const/4 " + reg + ", 0x1";
                            if (!expectedConst.equals(nextNonEmpty)) {
                                if (k < lines.size() && lines.get(k).trim().isEmpty()) {
                                    out.add("\n");
                                }
                                out.add("    " + expectedConst + "\n");
                                changed++;
                            }
                            i = j + 1;
                            continue;
                        }
                    }
                }
                i++;
            }

            if (changed > 0) {
                writeUtf8(tgt, String.join("", out));
                recordPatch(tgt, tgt.getFileName().toString(), "isBuildConsistent ajustado (" + changed + " ocorrencia(s))");
            } else {
                recordSkip(tgt.getFileName().toString(), "padrao isBuildConsistent nao alterado");
            }
        }
    }

    // ==================== PATCH 14: DSV A16 / A17 ====================
    private Path findOne(List<Path> roots, String filename) {
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            List<Path> found = findFilesByName(root, filename);
            if (!found.isEmpty()) return found.get(0);
        }
        return null;
    }

    private void applyDsvA16() throws IOException {
        Path fw = workDir.resolve("framework_unpacked");
        Path sv = workDir.resolve("services_unpacked");
        Path mi = workDir.resolve("miui_services_unpacked");

        List<Path> fwSmali = listSmaliDirs(fw);
        List<Path> svSmali = listSmaliDirs(sv);
        List<Path> miSmali = listSmaliDirs(mi);

        if (!fwSmali.isEmpty()) {
            patchPackageParser(fwSmali);
            patchV2Verifier(fwSmali);
            patchV3Verifier(fwSmali);
            patchApkSignatureVerifier(fwSmali);
            patchApkSigningBlockUtils(fwSmali);
            patchStrictJar(fwSmali);
        }
        if (!svSmali.isEmpty()) {
            patchServices(svSmali);
        }
        if (!miSmali.isEmpty()) {
            patchMiuiPmsImpl(miSmali);
        }
    }

    private void patchPackageParser(List<Path> smaliRoots) throws IOException {
        Path tgt = findOne(smaliRoots, "PackageParser.smali");
        if (tgt == null) {
            recordSkip("PackageParser.smali", "nao encontrado");
        } else {
            List<String> lines = splitLinesKeepEnding(readUtf8(tgt));
            List<String> out = new ArrayList<>();
            boolean inCollect = false, inCommon = false;
            int changed = 0;

            for (String line : lines) {
                String s = line.trim();
                if (s.startsWith(".method") && s.contains("collectCertificates(") && s.endsWith("Z)V")) {
                    inCollect = true;
                } else if (inCollect && s.startsWith(".end method")) {
                    inCollect = false;
                }
                if (inCollect && s.contains("if-eqz p2")) {
                    out.add("    const/4 v1, 0x1\n");
                    changed++;
                }

                if (s.startsWith(".method") && s.contains("parseBaseApkCommon(")) {
                    inCommon = true;
                } else if (inCommon && s.startsWith(".end method")) {
                    inCommon = false;
                }
                if (inCommon && s.contains("if-nez v14")) {
                    out.add("    const/4 v14, 0x1\n");
                    changed++;
                }
                out.add(line);
            }
            if (changed > 0) {
                writeUtf8(tgt, String.join("", out));
                recordPatch(tgt.getFileName().toString(), changed + " desvio(s) ajustado(s)");
            } else {
                recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
            }
        }

        Path tgt2 = findOne(smaliRoots, "PackageParser$PackageParserException.smali");
        if (tgt2 != null) {
            List<String> lines = splitLinesKeepEnding(readUtf8(tgt2));
            List<String> out = new ArrayList<>();
            int changed2 = 0;
            for (String line : lines) {
                out.add(line);
                if (line.contains("iput p1, p0, Landroid/content/pm/PackageParser$PackageParserException;->error:I")) {
                    out.add("    const/4 p1, 0x0\n");
                    changed2++;
                }
            }
            if (changed2 > 0) {
                writeUtf8(tgt2, String.join("", out));
                recordPatch(tgt2.getFileName().toString(), changed2 + " erro(s) zerado(s)");
            } else {
                recordSkip(tgt2.getFileName().toString(), "sem padrao correspondente");
            }
        }

        for (String fn : Arrays.asList("PackageParser$SigningDetails.smali", "SigningDetails.smali")) {
            Path tgt3 = findOne(smaliRoots, fn);
            if (tgt3 == null) continue;
            String orig = readUtf8(tgt3);
            String txt = orig.replaceAll(
                "(?s)(\\.method[^\\n]*checkCapability[^\\n]*\\n)(.*?)(\\.end method)",
                "$1    .registers 3\n    const/4 p0, 0x1\n    return p0\n$3"
            );
            txt = txt.replaceAll(
                "(?s)(\\.method[^\\n]*hasAncestorOrSelf[^\\n]*\\n)(.*?)(\\.end method)",
                "$1    .registers 2\n    const/4 p0, 0x1\n    return p0\n$3"
            );
            if (!txt.equals(orig)) {
                writeUtf8(tgt3, txt);
                recordPatch(tgt3.getFileName().toString(), "capabilities ajustadas");
            } else {
                recordSkip(tgt3.getFileName().toString(), "sem padrao correspondente");
            }
        }
    }

    private void patchV2Verifier(List<Path> smaliRoots) throws IOException {
        Path tgt = findOne(smaliRoots, "ApkSignatureSchemeV2Verifier.smali");
        if (tgt == null) {
            recordSkip("ApkSignatureSchemeV2Verifier.smali", "nao encontrado");
            return;
        }
        List<String> lines = splitLinesKeepEnding(readUtf8(tgt));
        List<String> out = new ArrayList<>();
        boolean inM = false;
        List<Integer> idxs = new ArrayList<>();
        for (String line : lines) {
            String s = line.trim();
            if (s.startsWith(".method") && s.contains("verifySigner(Ljava/nio/ByteBuffer;Ljava/util/Map;Ljava/security/cert/CertificateFactory;)")) {
                inM = true;
            } else if (inM && s.startsWith(".end method")) {
                inM = false;
            }
            if (inM && "move-result v0".equals(s)) {
                idxs.add(out.size());
            }
            out.add(line);
        }
        if (!idxs.isEmpty()) {
            out.set(idxs.get(idxs.size() - 1), "    const/4 v0, 0x1\n");
            writeUtf8(tgt, String.join("", out));
            recordPatch(tgt.getFileName().toString(), "signer v2 forcado");
        } else {
            recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
        }
    }

    private void patchV3Verifier(List<Path> smaliRoots) throws IOException {
        Path tgt = findOne(smaliRoots, "ApkSignatureSchemeV3Verifier.smali");
        if (tgt == null) {
            recordSkip("ApkSignatureSchemeV3Verifier.smali", "nao encontrado");
            return;
        }
        List<String> lines = splitLinesKeepEnding(readUtf8(tgt));
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String line : lines) {
            String s = line.trim();
            if (s.startsWith(".method") && s.contains("verifySigner(Ljava/nio/ByteBuffer;Ljava/util/Map;Ljava/security/cert/CertificateFactory;)")) {
                inM = true;
            } else if (inM && s.startsWith(".end method")) {
                inM = false;
            }
            if (inM && "move-result v0".equals(s)) {
                int k = out.size() - 1;
                while (k >= 0 && out.get(k).trim().isEmpty()) k--;
                if (k >= 0 && "invoke-static {v9, v3}, Ljava/security/MessageDigest;->isEqual([B[B)Z".equals(out.get(k).trim())) {
                    out.add("    const/4 v0, 0x1\n");
                    changed = true;
                    continue;
                }
            }
            out.add(line);
        }
        if (changed) {
            writeUtf8(tgt, String.join("", out));
            recordPatch(tgt.getFileName().toString(), "signer v3 forcado");
        } else {
            recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
        }
    }

    private void patchApkSignatureVerifier(List<Path> smaliRoots) throws IOException {
        Path tgt = findOne(smaliRoots, "ApkSignatureVerifier.smali");
        if (tgt == null) {
            recordSkip("ApkSignatureVerifier.smali", "nao encontrado");
            return;
        }
        List<String> lines = splitLinesKeepEnding(readUtf8(tgt));
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String line : lines) {
            String s = line.trim();
            if (s.startsWith(".method") && s.contains("getMinimumSignatureSchemeVersionForTargetSdk")) {
                inM = true;
                out.add(line);
                out.add("    .registers 1\n");
                out.add("    const/4 v0, 0x0\n");
                out.add("    return v0\n");
                changed = true;
                continue;
            } else if (inM && s.startsWith(".end method")) {
                out.add(line);
                inM = false;
                continue;
            } else if (inM) {
                continue;
            }
            if (s.contains("invoke-static {p0, p1, p3}, Landroid/util/apk/ApkSignatureVerifier;->verifyV1Signature(")) {
                out.add("    const p3, 0x0\n");
                changed = true;
            }
            out.add(line);
        }
        if (changed) {
            writeUtf8(tgt, String.join("", out));
            recordPatch(tgt.getFileName().toString(), "min scheme e v1 ajustados");
        } else {
            recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
        }
    }

    private void patchApkSigningBlockUtils(List<Path> smaliRoots) throws IOException {
        Path tgt = findOne(smaliRoots, "ApkSigningBlockUtils.smali");
        if (tgt == null) {
            recordSkip("ApkSigningBlockUtils.smali", "nao encontrado");
            return;
        }
        List<String> lines = splitLinesKeepEnding(readUtf8(tgt));
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String line : lines) {
            String s = line.trim();
            if (s.startsWith(".method") && s.contains("verifyIntegrityFor1MbChunkBasedAlgorithm")) {
                inM = true;
            } else if (inM && s.startsWith(".end method")) {
                inM = false;
            }
            if (inM && "move-result v7".equals(s)) {
                out.add("    const/4 v7, 0x1\n");
                changed = true;
                continue;
            }
            out.add(line);
        }
        if (changed) {
            writeUtf8(tgt, String.join("", out));
            recordPatch(tgt.getFileName().toString(), "integridade 1Mb ajustada");
        } else {
            recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
        }
    }

    private void patchStrictJar(List<Path> smaliRoots) throws IOException {
        Path v = findOne(smaliRoots, "StrictJarVerifier.smali");
        if (v != null) {
            List<String> lines = splitLinesKeepEnding(readUtf8(v));
            List<String> out = new ArrayList<>();
            boolean inM = false, changed = false;
            for (String line : lines) {
                String s = line.trim();
                if (s.startsWith(".method") && s.contains("verifyMessageDigest")) {
                    inM = true;
                    out.add(line);
                    out.add("    .registers 2\n");
                    out.add("    const/4 v0, 0x1\n");
                    out.add("    return v0\n");
                    changed = true;
                    continue;
                }
                if (inM && s.startsWith(".end method")) {
                    out.add(line);
                    inM = false;
                    continue;
                }
                if (inM) continue;
                out.add(line);
            }
            if (changed) {
                writeUtf8(v, String.join("", out));
                recordPatch(v.getFileName().toString(), "digest liberado");
            } else {
                recordSkip(v.getFileName().toString(), "sem padrao correspondente");
            }
        }

        Path f = findOne(smaliRoots, "StrictJarFile.smali");
        if (f != null) {
            List<String> lines = splitLinesKeepEnding(readUtf8(f));
            List<String> out = new ArrayList<>();
            boolean inM = false;
            int changed = 0;
            for (String line : lines) {
                String s = line.trim();
                if (s.startsWith(".method") && s.contains("<init>(Ljava/lang/String;Ljava/io/FileDescriptor;ZZ)V")) {
                    inM = true;
                } else if (inM && s.startsWith(".end method")) {
                    inM = false;
                }
                if (inM && ("if-eqz v6, :cond_56".equals(s) || ":cond_56".equals(s))) {
                    changed++;
                    continue;
                }
                out.add(line);
            }
            if (changed > 0) {
                writeUtf8(f, String.join("", out));
                recordPatch(f.getFileName().toString(), changed + " linha(s) removida(s)");
            } else {
                recordSkip(f.getFileName().toString(), "sem padrao correspondente");
            }
        }

        Path parsingFile = findOne(smaliRoots, "ParsingPackageUtils.smali");
        if (parsingFile != null) {
            List<String> lines = splitLinesKeepEnding(readUtf8(parsingFile));
            List<String> out = new ArrayList<>();
            boolean inMethod = false, inParseSharedUser = false, foundIfEqz = false, changed = false;
            for (String line : lines) {
                String s = line.trim();
                if (s.startsWith(".method") && s.contains("parseSharedUser")) {
                    inMethod = true;
                    inParseSharedUser = true;
                    out.add(line);
                    continue;
                }
                if (inMethod && s.startsWith(".end method")) {
                    inMethod = false;
                    inParseSharedUser = false;
                    foundIfEqz = false;
                    out.add(line);
                    continue;
                }
                if (inParseSharedUser && "if-eqz v4".equals(s) && !foundIfEqz) {
                    foundIfEqz = true;
                    changed = true;
                    out.add("    const/4 v4, 0x0\n");
                    out.add(line);
                    continue;
                }
                out.add(line);
            }
            if (changed) {
                writeUtf8(parsingFile, String.join("", out));
                recordPatch(parsingFile.getFileName().toString(), "parseSharedUser ajustado");
            } else {
                recordSkip(parsingFile.getFileName().toString(), "sem padrao correspondente");
            }
        }
    }

    private void patchServices(List<Path> smaliRoots) throws IOException {
        Path f1 = findOne(smaliRoots, "PackageManagerServiceUtils.smali");
        if (f1 != null) {
            List<String> lines = splitLinesKeepEnding(readUtf8(f1));
            List<String> out = new ArrayList<>();
            boolean inM = false, changed = false;
            for (String ln : lines) {
                String s = ln.trim();
                if (s.startsWith(".method") && s.contains("checkDowngrade")) {
                    inM = true;
                    out.add(ln);
                    out.add("    .locals 0\n    return-void\n");
                    changed = true;
                    continue;
                }
                if (inM && s.startsWith(".end method")) {
                    out.add(ln);
                    inM = false;
                    continue;
                }
                if (inM) continue;
                out.add(ln);
            }
            if (changed) {
                writeUtf8(f1, String.join("", out));
                recordPatch(f1.getFileName().toString(), "checkDowngrade neutralizado");
            } else {
                recordSkip(f1.getFileName().toString(), "sem padrao correspondente");
            }
        }

        Path f2 = findOne(smaliRoots, "KeySetManagerService.smali");
        if (f2 != null) {
            List<String> lines = splitLinesKeepEnding(readUtf8(f2));
            List<String> out = new ArrayList<>();
            boolean inM = false, changed = false;
            for (String ln : lines) {
                String s = ln.trim();
                if (s.startsWith(".method") && s.contains("shouldCheckUpgradeKeySetLocked")) {
                    inM = true;
                    out.add(ln);
                    out.add("    .locals 1\n    const/4 v0, 0x0\n    return v0\n");
                    changed = true;
                    continue;
                }
                if (inM && s.startsWith(".end method")) {
                    out.add(ln);
                    inM = false;
                    continue;
                }
                if (inM) continue;
                out.add(ln);
            }
            if (changed) {
                writeUtf8(f2, String.join("", out));
                recordPatch(f2.getFileName().toString(), "shouldCheckUpgradeKeySetLocked -> false");
            } else {
                recordSkip(f2.getFileName().toString(), "sem padrao correspondente");
            }
        }

        Path f3 = findOne(smaliRoots, "InstallPackageHelper.smali");
        if (f3 != null) {
            List<String> lines = splitLinesKeepEnding(readUtf8(f3));
            List<String> out = new ArrayList<>();
            int changed = 0;
            for (int i = 0; i < lines.size(); i++) {
                String ln = lines.get(i);
                String s = ln.trim();
                if (s.contains("if-eqz v12")) {
                    int j = i + 1;
                    while (j < lines.size() && lines.get(j).trim().isEmpty()) j++;
                    if (j < lines.size() && "invoke-interface {p1}, Lcom/android/server/pm/pkg/AndroidPackage;->isLeavingSharedUser()Z".equals(lines.get(j).trim())) {
                        out.add("    const/4 v0, 0x1\n");
                        changed++;
                    }
                }
                out.add(ln);
            }
            if (changed > 0) {
                writeUtf8(f3, String.join("", out));
                recordPatch(f3.getFileName().toString(), changed + " checagem(ns) ajustada(s)");
            } else {
                recordSkip(f3.getFileName().toString(), "sem padrao correspondente");
            }
        }

        Path f4 = findOne(smaliRoots, "ReconcilePackageUtils.smali");
        if (f4 != null) {
            String txt = readUtf8(f4);
            int idx = txt.indexOf("const/4 v0, 0x0");
            if (idx >= 0) {
                String updated = txt.substring(0, idx) + "const/4 v0, 0x1" + txt.substring(idx + "const/4 v0, 0x0".length());
                writeUtf8(f4, updated);
                recordPatch(f4.getFileName().toString(), "reconcile ajustado");
            } else {
                recordSkip(f4.getFileName().toString(), "sem padrao correspondente");
            }
        }
    }

    private void patchMiuiPmsImpl(List<Path> smaliRoots) throws IOException {
        Path f = findOne(smaliRoots, "PackageManagerServiceImpl.smali");
        if (f == null) {
            recordSkip("PackageManagerServiceImpl.smali", "miui nao encontrado");
            return;
        }
        List<String> lines = splitLinesKeepEnding(readUtf8(f));
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith(".method") && s.contains("verifyIsolationViolation")) {
                inM = true;
                out.add(ln);
                out.add("    .registers 3\n    return-void\n");
                changed = true;
                continue;
            }
            if (s.startsWith(".method") && s.contains("canBeUpdate(")) {
                inM = true;
                out.add(ln);
                out.add("    .registers 2\n    return-void\n");
                changed = true;
                continue;
            }
            if (inM && s.startsWith(".end method")) {
                out.add(ln);
                inM = false;
                continue;
            }
            if (inM) continue;
            out.add(ln);
        }
        if (changed) {
            writeUtf8(f, String.join("", out));
            recordPatch(f.getFileName().toString(), "bloqueios MIUI neutralizados");
        } else {
            recordSkip(f.getFileName().toString(), "sem padrao correspondente");
        }
    }

    // ==================== PATCH 19: FCM DELAY FIX ====================
    private void applyFcmDelayFix() throws IOException {
        boolean disableSleep = "1".equals(System.getenv("DSV_NO_SLEEP")) || "true".equalsIgnoreCase(System.getenv("DSV_NO_SLEEP"));

        // 1. miui-services.jar
        Path miuiDir = workDir.resolve("miui_services_unpacked");
        if (!Files.isDirectory(miuiDir)) {
            recordSkip("miui-services.jar", "miui_services_unpacked nao encontrado");
        } else {
            for (String clsName : Arrays.asList(
                "BroadcastQueueModernStubImpl.smali",
                "ProcessManagerService.smali",
                "ProcessSceneCleaner.smali"
            )) {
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

            List<Path> pmConfigs = findFilesByName(miuiDir, "PolicyManagerConfig.smali");
            if (pmConfigs.isEmpty()) {
                recordSkip("PolicyManagerConfig.smali", "nao encontrado em miui-services.jar");
            } else {
                String cnModelReplacement =
                    ".method public static isCnModel()Z\n" +
                    "    .locals 1\n\n" +
                    "    const/4 v0, 0x0\n\n" +
                    "    return v0\n" +
                    ".end method";
                String setCnModelReplacement =
                    ".method public static setCnModel(Z)V\n" +
                    "    .locals 1\n\n" +
                    "    const/4 v0, 0x0\n\n" +
                    "    sput-boolean v0, Lcom/miui/server/greeze/PolicyManagerConfig;->sCnModel:Z\n\n" +
                    "    const/4 v0, 0x1\n\n" +
                    "    sput-boolean v0, Lcom/miui/server/greeze/power/ConfigManager;->isGlobal:Z\n\n" +
                    "    return-void\n" +
                    ".end method";

                for (Path tgt : pmConfigs) {
                    String content = readUtf8(tgt);
                    String updated = content;
                    int changes = 0;

                    Matcher m1 = Pattern.compile(
                        "^[ \\t]*\\.method public static isCnModel\\(\\)Z\\b[^\\r\\n]*\\r?\\n.*?^[ \\t]*\\.end method\\b",
                        Pattern.MULTILINE | Pattern.DOTALL
                    ).matcher(updated);
                    if (m1.find()) {
                        updated = m1.replaceFirst(Matcher.quoteReplacement(cnModelReplacement));
                        changes++;
                    }

                    Matcher m2 = Pattern.compile(
                        "^[ \\t]*\\.method public static setCnModel\\(Z\\)V\\b[^\\r\\n]*\\r?\\n.*?^[ \\t]*\\.end method\\b",
                        Pattern.MULTILINE | Pattern.DOTALL
                    ).matcher(updated);
                    if (m2.find()) {
                        updated = m2.replaceFirst(Matcher.quoteReplacement(setCnModelReplacement));
                        changes++;
                    }

                    if (changes > 0) {
                        writeUtf8(tgt, updated);
                        recordPatch(tgt, "PolicyManagerConfig.smali", "isCnModel/setCnModel ajustados (" + changes + ")");
                    } else {
                        recordSkip("PolicyManagerConfig.smali", "metodos isCnModel/setCnModel nao encontrados");
                    }
                }
            }
        }

        // 2. PowerKeeper.apk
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
                String sig = ".method private onGoogleReachabilityChanged(Z)V";
                if (injectAfterLocalsSimple(tgt, sig, "const/4 p1, 0x1")) {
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

        if (!disableSleep) {
            for (String clsName : Arrays.asList("PhoneSleepModeController.smali", "PadSleepModeController.smali")) {
                List<Path> targets = findFilesByName(pkDir, clsName);
                if (targets.isEmpty()) {
                    recordSkip(clsName, "nao encontrado em PowerKeeper.apk");
                } else {
                    for (Path tgt : targets) {
                        String content = readUtf8(tgt);
                        Matcher m = Pattern.compile(
                            "(^[ \\t]*\\.method[^\\r\\n]*applySleepConfig[^\\r\\n]*\\r?\\n)(.*?)(^[ \\t]*\\.end method\\b)",
                            Pattern.MULTILINE | Pattern.DOTALL
                        ).matcher(content);
                        if (m.find()) {
                            String body = m.group(2);
                            String patchedBody = body
                                .replaceAll("[^\\r\\n]*WifiManager;->setWifiEnabled\\(Z\\)Z[^\\r\\n]*", "    nop")
                                .replaceAll("[^\\r\\n]*CommonAdapter;->setDataEnabled\\(Landroid/telephony/TelephonyManager;Z\\)V[^\\r\\n]*", "    nop");
                            if (!patchedBody.equals(body)) {
                                String updated = content.substring(0, m.start(2)) + patchedBody + content.substring(m.end(2));
                                writeUtf8(tgt, updated);
                                recordPatch(tgt, clsName, "applySleepConfig wifi/data keepalive");
                            } else {
                                recordSkip(clsName, "sem chamadas wifi/data em applySleepConfig");
                            }
                        } else {
                            recordSkip(clsName, "applySleepConfig nao encontrado");
                        }
                    }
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
        String updated = content.substring(0, idx) + injected + content.substring(endIdx);
        writeUtf8(file, updated);
        return true;
    }

    // ==================== PIPELINE ====================
    public void applySelectedPatch() throws IOException {
        switch (mode) {
            case "sysfix":
                System.out.println("\nAplicando Correcao Internal Error Android System (API " + apiLevel + ")...");
                applyAndroidSystemFix();
                break;
            case "fpsprops":
                System.out.println("\nAplicando Spoof Games unlock Graficos e FPS (API " + apiLevel + ")...");
                applyFpsPropsPatch();
                break;
            case "devicelevel":
                System.out.println("\nAplicando Unlock DeviceLevel (v:1,c:3,g:3) (API " + apiLevel + ")...");
                applyDeviceLevelPatch();
                break;
            case "oneplus_clock":
                System.out.println("\nAplicando Adicionar Clock OnePlus em MiuiSystemUI.apk (API " + apiLevel + ")...");
                applyOneplusClockPatch();
                break;
            case "fcm_fix":
                System.out.println("\nAplicando Fix Delay Notification / FCM (API " + apiLevel + ")...");
                applyFcmDelayFix();
                break;
            default:
                System.out.println("\nAplicando DSV (Android " + androidVersion + " / API " + apiLevel + ")...");
                applyDsvA16();
                break;
        }

        Path reportPath = outputDir.resolve(reportName);
        writeUtf8(reportPath, buildJsonReport());
        System.out.println("Relatorio salvo em: " + reportPath);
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
            if (!hasError) {
                System.out.println("    " + tagOk("OK") + " " + jarName + ": classes compiladas");
            }
        }
        return allOk;
    }

    public void repackAllJarFiles() throws IOException {
        System.out.println("\nEmpacotando JARs/APKs (alinhamento 4-byte + ZIP_STORED em resources.arsc)");
        for (Map.Entry<String, String> entry : unpackDirs.entrySet()) {
            String jarName = entry.getKey();
            if (!targetJars.contains(jarName)) continue;

            Path dirPath = workDir.resolve(entry.getValue());
            if (!Files.isDirectory(dirPath)) continue;

            Path outJar = workDir.resolve(jarName);
            boolean isApk = jarName.toLowerCase(Locale.ROOT).endsWith(".apk");

            List<Path> allFiles = new ArrayList<>();
            Files.walkFileTree(dirPath, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    allFiles.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
            allFiles.sort(Comparator.comparing(p -> dirPath.relativize(p).toString().replace('\\', '/')));

            List<Path> storedFiles = new ArrayList<>();
            List<Path> deflatedFiles = new ArrayList<>();
            for (Path f : allFiles) {
                String rel = dirPath.relativize(f).toString().replace('\\', '/');
                if (!isApk || "resources.arsc".equals(rel)) {
                    storedFiles.add(f);
                } else {
                    deflatedFiles.add(f);
                }
            }

            try (CountingOutputStream cos = new CountingOutputStream(new BufferedOutputStream(Files.newOutputStream(outJar)));
                 ZipOutputStream zos = new ZipOutputStream(cos)) {

                for (Path f : storedFiles) {
                    String rel = dirPath.relativize(f).toString().replace('\\', '/');
                    writeAlignedStoredEntry(zos, cos, f, rel);
                }
                for (Path f : deflatedFiles) {
                    String rel = dirPath.relativize(f).toString().replace('\\', '/');
                    ZipEntry ze = new ZipEntry(rel);
                    ze.setMethod(ZipEntry.DEFLATED);
                    zos.putNextEntry(ze);
                    Files.copy(f, zos);
                    zos.closeEntry();
                }
            }

            Path finalOut = outputDir.resolve(jarName);
            Files.copy(outJar, finalOut, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("  " + tagOk("OK") + " Salvo apenas o arquivo final: " + finalOut);
            deleteRecursively(dirPath);
        }
    }

    private static void writeAlignedStoredEntry(ZipOutputStream zos, CountingOutputStream cos, Path file, String arcname) throws IOException {
        byte[] data = Files.readAllBytes(file);
        ZipEntry ze = new ZipEntry(arcname);
        ze.setMethod(ZipEntry.STORED);
        ze.setSize(data.length);
        ze.setCompressedSize(data.length);
        CRC32 crc = new CRC32();
        crc.update(data);
        ze.setCrc(crc.getValue());

        zos.flush();
        long nextDataOffset = cos.getCount() + 30 + arcname.getBytes(StandardCharsets.UTF_8).length;
        int padLen = (int) ((4 - (nextDataOffset % 4)) % 4);
        if (padLen > 0) {
            ze.setExtra(new byte[padLen]);
        }
        zos.putNextEntry(ze);
        zos.write(data);
        zos.closeEntry();
    }

    private static class CountingOutputStream extends FilterOutputStream {
        private long count = 0;
        CountingOutputStream(OutputStream out) { super(out); }
        long getCount() { return count; }
        @Override
        public void write(int b) throws IOException { out.write(b); count++; }
        @Override
        public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); count += len; }
    }

    public void cleanup() {
        if (workDir != null) {
            deleteRecursively(workDir);
        }
    }

    private String buildJsonReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"mode\": \"").append(escapeJson(mode)).append("\",\n");
        sb.append("  \"android_version\": ").append(androidVersion).append(",\n");
        sb.append("  \"api_level\": ").append(apiLevel).append(",\n");
        sb.append("  \"input_dir\": \"").append(escapeJson(inputDir.toString())).append("\",\n");
        sb.append("  \"output_dir\": \"").append(escapeJson(outputDir.toString())).append("\",\n");
        sb.append("  \"patched_files\": [\n");
        for (int i = 0; i < patchedFiles.size(); i++) {
            Map<String, String> m = patchedFiles.get(i);
            sb.append("    {\"target\": \"").append(escapeJson(m.get("target")))
              .append("\", \"detail\": \"").append(escapeJson(m.get("detail"))).append("\"}");
            if (i < patchedFiles.size() - 1) sb.append(",");
            sb.append("\n");
        }
        sb.append("  ],\n");
        sb.append("  \"skipped_files\": [\n");
        for (int i = 0; i < skippedFiles.size(); i++) {
            Map<String, String> m = skippedFiles.get(i);
            sb.append("    {\"target\": \"").append(escapeJson(m.get("target")))
              .append("\", \"reason\": \"").append(escapeJson(m.get("reason"))).append("\"}");
            if (i < skippedFiles.size() - 1) sb.append(",");
            sb.append("\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String escapeJson(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String readUtf8(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private static void writeUtf8(Path p, String content) throws IOException {
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> splitLinesKeepEnding(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines.add(text.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < text.length()) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    private static List<Path> findFilesByName(Path root, String exactName) {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(root)) return result;
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (exactName.equals(file.getFileName().toString())) {
                        result.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {}
        result.sort(Comparator.comparing(Path::toString));
        return result;
    }

    private static List<Path> findFilesByExt(Path root, String ext) throws IOException {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(root)) return result;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.getFileName().toString().endsWith(ext)) {
                    result.add(file);
                }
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
        String baseArg = args.length > 1 ? args[1] : "/data/local/UnpackerDSV_MOD";
        Path basePath = Paths.get(baseArg);

        Main app = new Main(mode, 16, basePath);
        try {
            if (!app.initDirs()) System.exit(1);
            if (!app.checkTools()) System.exit(1);
            List<String> existing = app.checkTargetFiles();
            if (!existing.isEmpty()) {
                boolean unpackedOk = true;
                for (String jar : existing) {
                    if (!app.unpackJar(jar)) {
                        unpackedOk = false;
                    }
                }
                if (!unpackedOk) {
                    System.out.println("\n" + tagErr("ERRO") + " Falha na extracao/decompilacao DEX. Empacotamento cancelado.");
                    return;
                }
                app.applySelectedPatch();
                if (app.repackAllClasses()) {
                    app.repackAllJarFiles();
                    System.out.println("\n" + tagOk("OK") + " Concluido! Arquivos finais em: " + app.outputDir);
                } else {
                    System.out.println("\n" + tagErr("ERRO") + " Empacotamento cancelado devido a falha na compilacao smali.");
                }
            }
        } catch (Exception e) {
            System.out.println(tagErr("ERRO") + " Excecao fatal: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        } finally {
            app.cleanup();
        }
    }
}
