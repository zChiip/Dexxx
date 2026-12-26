import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

public class Main {
    private final String mode;
    private final int androidVersion;
    private final int apiLevel;
    private final int smaliApiLevel;
    private final Path baseDir;
    private final Path inputDir;
    private final Path outputDir;
    private final Path fpsDir;
    private final Path workDir;
    private final String reportName;

    private final List<String> patched = new ArrayList<>();
    private final List<String> skipped = new ArrayList<>();

    private static final Map<String, String> UNPACK_DIRS = new LinkedHashMap<>();
    static {
        UNPACK_DIRS.put("framework.jar", "framework_unpacked");
        UNPACK_DIRS.put("services.jar", "services_unpacked");
        UNPACK_DIRS.put("miui-services.jar", "miui_services_unpacked");
        UNPACK_DIRS.put("MiuiBooster.jar", "miui_booster_unpacked");
        UNPACK_DIRS.put("MiuiSystemUI.apk", "miui_systemui_unpacked");
        UNPACK_DIRS.put("PowerKeeper.apk", "powerkeeper_unpacked");
    }

    public Main(String mode, int androidVersion, Path baseDir, Path inputDir, Path outputDir, Path fpsDir) throws IOException {
        this.mode = mode;
        this.androidVersion = androidVersion;
        this.baseDir = baseDir;
        this.inputDir = inputDir;
        this.outputDir = outputDir;
        this.fpsDir = fpsDir;

        int defaultApi = androidVersion >= 16 ? 36 : 35;
        this.apiLevel = parseEnvInt("DSV_A16_ANDROID_API", parseEnvInt("DSV_ANDROID_API", defaultApi));
        this.smaliApiLevel = parseEnvInt("DSV_A16_SMALI_API", parseEnvInt("DSV_SMALI_API", 33));

        switch (mode) {
            case "sysfix": this.reportName = "sysfix_report.json"; break;
            case "fpsprops": this.reportName = "unlock_fps_report.json"; break;
            case "devicelevel": this.reportName = "devicelevel_report.json"; break;
            case "oneplus_clock": this.reportName = "oneplus_clock_report.json"; break;
            case "fix_notif_delay": this.reportName = "fix_notif_delay_report.json"; break;
            default: this.reportName = "dsv_a16_report.json"; break;
        }

        Files.createDirectories(inputDir);
        Files.createDirectories(outputDir);
        Files.createDirectories(fpsDir);
        this.workDir = Files.createTempDirectory("ci_" + mode + "_");
    }

    private static int parseEnvInt(String key, int fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) return fallback;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    public static void main(String[] args) {
        try {
            String mode = "dsv16";
            int androidVer = 16;
            Path base = Paths.get(".").toAbsolutePath().normalize();
            Path input = base.resolve("input");
            Path output = base.resolve("output");
            Path fps = base.resolve("assets/fps");

            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--mode": mode = args[++i]; break;
                    case "--android-version": androidVer = Integer.parseInt(args[++i]); break;
                    case "--base": base = Paths.get(args[++i]).toAbsolutePath().normalize(); break;
                    case "--input": input = Paths.get(args[++i]).toAbsolutePath().normalize(); break;
                    case "--output": output = Paths.get(args[++i]).toAbsolutePath().normalize(); break;
                    case "--fps-dir": fps = Paths.get(args[++i]).toAbsolutePath().normalize(); break;
                }
            }

            Main patcher = new Main(mode, androidVer, base, input, output, fps);
            patcher.run();
            System.out.println("[OK] Concluido! Arquivos finais em: " + output);
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private List<String> getTargetJars() {
        switch (mode) {
            case "sysfix": return Collections.singletonList("services.jar");
            case "fpsprops": return Collections.singletonList("framework.jar");
            case "devicelevel": return Collections.singletonList("MiuiBooster.jar");
            case "oneplus_clock": return Collections.singletonList("MiuiSystemUI.apk");
            case "fix_notif_delay": return Arrays.asList("PowerKeeper.apk", "miui-services.jar", "MiuiSystemUI.apk");
            default: return Arrays.asList("framework.jar", "services.jar", "miui-services.jar");
        }
    }

    private void recordPatch(String target, String detail) {
        patched.add("{\"target\":" + jsonQuote(target) + ",\"detail\":" + jsonQuote(detail) + "}");
        System.out.println("  [PATCH] " + target + " (" + detail + ")");
    }

    private void recordSkip(String target, String reason) {
        skipped.add("{\"target\":" + jsonQuote(target) + ",\"reason\":" + jsonQuote(reason) + "}");
        System.out.println("  [SKIP] " + target + ": " + reason);
    }

    private static String jsonQuote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    public void run() throws Exception {
        try {
            List<String> targets = getTargetJars();
            if ("fpsprops".equals(mode) && findFpsSmali() == null) {
                throw new FileNotFoundException("Phone_GamesPropsUtils.smali nao encontrado em " + fpsDir + " ou " + baseDir);
            }

            validateStrictInputs(targets);

            List<String> existing = new ArrayList<>();
            for (String jar : targets) {
                Path src = resolveInput(jar);
                if (src != null) {
                    Path dst = workDir.resolve(jar);
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    System.out.println("  -> Origem de " + jar + ": " + src);
                    existing.add(jar);
                }
            }
            if (existing.isEmpty()) {
                throw new FileNotFoundException("Nenhum arquivo necessario encontrado para o modo " + mode);
            }

            for (String jar : existing) {
                Path outDir = workDir.resolve(UNPACK_DIRS.get(jar));
                unzip(workDir.resolve(jar), outDir);
                decompileDex(outDir, jar);
            }

            applySelectedPatch();
            writeReport();

            for (String jar : existing) {
                Path outDir = workDir.resolve(UNPACK_DIRS.get(jar));
                recompileDex(outDir, jar);
                Path packed = workDir.resolve(jar);
                repackAligned(outDir, packed, jar.toLowerCase(Locale.ROOT).endsWith(".apk"));
                Path finalOut = outputDir.resolve(jar);
                Files.copy(packed, finalOut, StandardCopyOption.REPLACE_EXISTING);
                System.out.println("  [OK] Salvo: " + finalOut);
                deleteRecursive(outDir);
            }
        } finally {
            deleteRecursive(workDir);
        }
    }

    private void validateStrictInputs(List<String> targets) throws IOException {
        Set<String> allowed = new HashSet<>(targets);
        if (allowed.contains("PowerKeeper.apk")) allowed.add("powerkeeper.apk");

        try (var stream = Files.list(inputDir)) {
            List<String> wrong = stream
                .filter(Files::isRegularFile)
                .map(p -> p.getFileName().toString())
                .filter(n -> !"out".equals(n) && !allowed.contains(n))
                .sorted()
                .toList();
            if (!wrong.isEmpty()) {
                throw new IllegalArgumentException("Arquivo(s) incompativel(is) com '" + mode + "': " + String.join(", ", wrong));
            }
        }

        List<String> missing = new ArrayList<>();
        for (String req : targets) {
            if (resolveInput(req) == null) missing.add(req);
        }
        if (!missing.isEmpty()) {
            throw new FileNotFoundException("Faltam arquivo(s) obrigatorio(s) para '" + mode + "': " + String.join(", ", missing));
        }
    }

    private Path resolveInput(String jar) {
        List<Path> cands = new ArrayList<>(Arrays.asList(inputDir.resolve(jar), baseDir.resolve(jar)));
        if ("PowerKeeper.apk".equals(jar)) {
            cands.add(inputDir.resolve("powerkeeper.apk"));
            cands.add(baseDir.resolve("powerkeeper.apk"));
        }
        for (Path c : cands) {
            if (Files.isRegularFile(c)) return c;
        }
        return null;
    }

    private Path findFpsSmali() throws IOException {
        Path[] fixed = { fpsDir.resolve("Phone_GamesPropsUtils.smali"), baseDir.resolve("Phone_GamesPropsUtils.smali") };
        for (Path p : fixed) {
            if (Files.isRegularFile(p)) return p;
        }
        if (Files.isDirectory(fpsDir)) {
            try (var stream = Files.walk(fpsDir)) {
                return stream.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".smali")).findFirst().orElse(null);
            }
        }
        return null;
    }

    private void decompileDex(Path outDir, String jarName) throws Exception {
        List<Path> dexFiles;
        try (var stream = Files.walk(outDir)) {
            dexFiles = stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".dex"))
                .sorted(Comparator.comparing((Path p) -> "classes.dex".equals(p.getFileName().toString()) ? 0 : 1)
                    .thenComparing(p -> p.getFileName().toString()))
                .toList();
        }
        if (dexFiles.isEmpty()) {
            System.out.println("[INFO] Sem arquivos DEX em " + jarName);
            return;
        }
        for (Path dex : dexFiles) {
            String stem = dex.getFileName().toString().replaceFirst("\\.dex$", "");
            Path smaliDir = outDir.resolve("smali_" + stem);
            deleteRecursive(smaliDir);
            Files.createDirectories(smaliDir);
            try {
                Class.forName("com.android.tools.baksmali.Main")
                    .getMethod("main", String[].class)
                    .invoke(null, (Object) new String[]{ "d", dex.toString(), "-o", smaliDir.toString() });
            } catch (java.lang.reflect.InvocationTargetException ite) {
                if (ite.getCause() instanceof Exception) throw (Exception) ite.getCause();
                throw ite;
            }
            System.out.println("  [OK] " + dex.getFileName() + " -> " + smaliDir.getFileName());
        }
    }

    private void recompileDex(Path outDir, String jarName) throws Exception {
        List<Path> smaliDirs = listSmaliDirs(outDir);
        if (smaliDirs.isEmpty()) return;
        System.out.println("\n  Recompilando DEX de " + jarName + "...");
        for (Path dir : smaliDirs) {
            String outDexName = dir.getFileName().toString().replace("smali_", "") + ".dex";
            Path outDex = dir.getParent().resolve(outDexName);
            try {
                Class.forName("com.android.tools.smali.Main")
                    .getMethod("main", String[].class)
                    .invoke(null, (Object) new String[]{
                        "a", dir.toString(), "-o", outDex.toString(), "--api", String.valueOf(smaliApiLevel)
                    });
            } catch (java.lang.reflect.InvocationTargetException ite) {
                if (ite.getCause() instanceof Exception) throw (Exception) ite.getCause();
                throw ite;
            }
            deleteRecursive(dir);
        }
        System.out.println("    [OK] " + jarName + ": classes compiladas");
    }

    private List<Path> listSmaliDirs(Path root) throws IOException {
        if (!Files.isDirectory(root)) return Collections.emptyList();
        try (var stream = Files.list(root)) {
            return stream.filter(p -> Files.isDirectory(p) && p.getFileName().toString().startsWith("smali_classes"))
                .sorted(Comparator.comparing((Path p) -> "smali_classes".equals(p.getFileName().toString()) ? 0 : 1)
                    .thenComparing(p -> p.getFileName().toString()))
                .toList();
        }
    }

    private void applySelectedPatch() throws IOException {
        switch (mode) {
            case "sysfix": applyAndroidSystemFix(); break;
            case "fpsprops": applyFpsPropsPatch(); break;
            case "devicelevel": applyDeviceLevelPatch(); break;
            case "oneplus_clock": applyOnePlusClockPatch(); break;
            case "fix_notif_delay": applyFixNotifDelay(); break;
            default: applyDsvA16(); break;
        }
    }

    private void writeReport() throws IOException {
        String json = "{\n"
            + "  \"mode\": " + jsonQuote(mode) + ",\n"
            + "  \"android_version\": " + androidVersion + ",\n"
            + "  \"api_level\": " + apiLevel + ",\n"
            + "  \"input_dir\": " + jsonQuote(inputDir.toString()) + ",\n"
            + "  \"output_dir\": " + jsonQuote(outputDir.toString()) + ",\n"
            + "  \"patched_files\": [" + String.join(", ", patched) + "],\n"
            + "  \"skipped_files\": [" + String.join(", ", skipped) + "]\n"
            + "}\n";
        Path report = outputDir.resolve(reportName);
        Files.writeString(report, json, StandardCharsets.UTF_8);
        System.out.println("Relatorio salvo em: " + report);
    }

    private void applyDeviceLevelPatch() throws IOException {
        Path mb = workDir.resolve("miui_booster_unpacked");
        List<Path> targets = findByName(mb, "DeviceLevelUtils.smali");
        if (targets.isEmpty()) {
            recordSkip("DeviceLevelUtils.smali", "nao encontrado em MiuiBooster.jar");
            return;
        }
        String replacement =
            ".method public initDeviceLevel()V\n"
            + "    .registers 2\n\n"
            + "    const-string v0, \"v:1,c:3,g:3\"\n\n"
            + "    .line 130\n"
            + "    invoke-direct {p0, v0}, Lcom/miui/performance/DeviceLevelUtils;->parseDeviceLevelList(Ljava/lang/String;)V\n\n"
            + "    .line 140\n"
            + "    return-void\n"
            + ".end method";
        Pattern pat = Pattern.compile(
            "^[ \\t]*\\.method[^\\r\\n]*\\binitDeviceLevel\\(\\)V\\b[^\\r\\n]*\\r?\\n.*?^[ \\t]*\\.end method\\b[^\\r\\n]*",
            Pattern.MULTILINE | Pattern.DOTALL
        );
        for (Path tgt : targets) {
            String txt = readUtf8(tgt);
            Matcher m = pat.matcher(txt);
            int count = 0;
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                count++;
            }
            m.appendTail(sb);
            if (count > 0) {
                writeUtf8(tgt, sb.toString());
                recordPatch(tgt.getFileName().toString(), "initDeviceLevel()V substituido (" + count + " ocorrencia(s))");
            } else {
                recordSkip(tgt.getFileName().toString(), "metodo initDeviceLevel()V nao encontrado");
            }
        }
    }

    private void applyOnePlusClockPatch() throws IOException {
        Path sysui = workDir.resolve("miui_systemui_unpacked");
        List<Path> targets = findByName(sysui, "MiuiClock.smali");
        if (targets.isEmpty()) {
            recordSkip("MiuiClock.smali", "nao encontrado em MiuiSystemUI.apk");
            return;
        }
        String block =
            ".method public final applyRedHourOne()V\n"
            + "    .registers 10\n\n"
            + "    invoke-virtual {p0}, Landroid/widget/TextView;->getText()Ljava/lang/CharSequence;\n"
            + "    move-result-object v0\n\n"
            + "    if-eqz v0, :cond_return\n\n"
            + "    invoke-interface {v0}, Ljava/lang/CharSequence;->toString()Ljava/lang/String;\n"
            + "    move-result-object v1\n\n"
            + "    const-string v2, \":\"\n"
            + "    invoke-virtual {v1, v2}, Ljava/lang/String;->indexOf(Ljava/lang/String;)I\n"
            + "    move-result v2\n\n"
            + "    if-lez v2, :cond_return\n\n"
            + "    const-string v5, \" \"\n"
            + "    invoke-virtual {v1, v5, v2}, Ljava/lang/String;->lastIndexOf(Ljava/lang/String;I)I\n"
            + "    move-result v5\n\n"
            + "    add-int/lit8 v3, v5, 0x1\n\n"
            + "    if-ge v3, v2, :cond_return\n\n"
            + "    invoke-virtual {v1, v3}, Ljava/lang/String;->charAt(I)C\n"
            + "    move-result v6\n\n"
            + "    const/16 v8, 0x30\n"
            + "    if-lt v6, v8, :cond_return\n\n"
            + "    const/16 v8, 0x39\n"
            + "    if-gt v6, v8, :cond_return\n\n"
            + "    new-instance v4, Landroid/text/SpannableString;\n"
            + "    invoke-direct {v4, v1}, Landroid/text/SpannableString;-><init>(Ljava/lang/CharSequence;)V\n\n"
            + "    new-instance v7, Landroid/text/style/ForegroundColorSpan;\n"
            + "    const v8, -0x10000\n"
            + "    invoke-direct {v7, v8}, Landroid/text/style/ForegroundColorSpan;-><init>(I)V\n\n"
            + "    add-int/lit8 v8, v3, 0x1\n"
            + "    const/16 v6, 0x21\n\n"
            + "    invoke-interface {v4, v7, v3, v8, v6}, Landroid/text/Spannable;->setSpan(Ljava/lang/Object;III)V\n\n"
            + "    invoke-virtual {p0, v4}, Landroid/widget/TextView;->setText(Ljava/lang/CharSequence;)V\n\n"
            + "    :cond_return\n"
            + "    return-void\n"
            + ".end method";

        String invokeLine = "    invoke-virtual {p0}, Lcom/android/systemui/statusbar/views/MiuiClock;->applyRedHourOne()V";

        for (Path tgt : targets) {
            String content = readUtf8(tgt);
            boolean modified = false;
            List<String> details = new ArrayList<>();

            if (!content.contains(".method public final applyRedHourOne()V")) {
                content = content.stripTrailing() + "\n\n" + block + "\n";
                modified = true;
                details.add("applyRedHourOne() adicionado");
            }

            content = injectClockHook(content,
                "(^[ \\t]*\\.method public final updateTime\\(\\)V\\b[^\\r\\n]*\\r?\\n)(.*?)(^[ \\t]*\\.end method\\b)",
                invokeLine, details, "updateTime()");
            content = injectClockHook(content,
                "(^[ \\t]*\\.method[^\\r\\n]*updateLightDarkTint\\$2\\b[^\\r\\n]*\\r?\\n)(.*?)(^[ \\t]*\\.end method\\b)",
                invokeLine, details, "updateLightDarkTint$2()");

            if (!details.isEmpty()) modified = true;
            if (modified) {
                writeUtf8(tgt, content);
                recordPatch(tgt.getFileName().toString(), String.join(", ", details));
            } else {
                recordSkip(tgt.getFileName().toString(), "blocos alvo nao encontrados em MiuiClock.smali");
            }
        }
    }

    private String injectClockHook(String content, String regex, String invokeLine, List<String> details, String label) {
        Pattern p = Pattern.compile(regex, Pattern.MULTILINE | Pattern.DOTALL);
        Matcher m = p.matcher(content);
        if (!m.find()) return content;
        String body = m.group(2).replaceAll("\\r?\\n[ \\t]*invoke-virtual \\{p0\\}, Lcom/android/systemui/statusbar/views/MiuiClock;->applyRedHourOne\\(\\)V\\r?\\n", "\n");
        String[] lines = body.split("(?<=\\n)");
        List<String> out = new ArrayList<>();
        int added = 0;
        for (String ln : lines) {
            if ("return-void".equals(ln.trim())) {
                String prev = "";
                for (int i = out.size() - 1; i >= 0; i--) {
                    if (!out.get(i).trim().isEmpty()) { prev = out.get(i).trim(); break; }
                }
                if (!prev.equals(invokeLine.trim())) {
                    out.add(invokeLine + "\n\n");
                    added++;
                }
            }
            out.add(ln);
        }
        if (added > 0) {
            details.add(label + " atualizado (" + added + ")");
            return content.substring(0, m.start(2)) + String.join("", out) + content.substring(m.end(2));
        }
        return content;
    }

    private void applyFpsPropsPatch() throws IOException {
        Path fw = workDir.resolve("framework_unpacked");
        Path srcSmali = findFpsSmali();
        if (srcSmali == null) {
            recordSkip("Phone_GamesPropsUtils.smali", "arquivo fonte nao encontrado");
            return;
        }
        List<Path> existingSmali = listSmaliDirs(fw);
        Path targetRoot = fw.resolve("smali_classes6");
        if (!Files.isDirectory(targetRoot)) {
            targetRoot = existingSmali.isEmpty() ? Files.createDirectories(targetRoot) : existingSmali.get(existingSmali.size() - 1);
        }
        Path destDir = targetRoot.resolve("com/android/internal/util/bg");
        Files.createDirectories(destDir);
        String content = readUtf8(srcSmali).replace(
            "Lcom/android/internal/util/bg/Phone_GamesPropsUtils;",
            "Lcom/android/internal/util/bg/GamesPropsUtils;"
        );
        writeUtf8(destDir.resolve("GamesPropsUtils.smali"), content);
        recordPatch("GamesPropsUtils.smali", "importado para " + targetRoot.getFileName());

        List<Path> threads = findByName(fw, "ActivityThread.smali");
        if (threads.isEmpty()) {
            recordSkip("ActivityThread.smali", "nao encontrado em framework_unpacked");
            return;
        }
        String createCtx = "invoke-static {v1, v0}, Landroid/app/ContextImpl;->createAppContext(Landroid/app/ActivityThread;Landroid/app/LoadedApk;)Landroid/app/ContextImpl;";
        for (Path at : threads) {
            List<String> lines = Files.readAllLines(at, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            int changed = 0;
            for (int i = 0; i < lines.size(); i++) {
                String ln = lines.get(i);
                out.add(ln);
                if (ln.trim().equals(createCtx)) {
                    int j = i + 1;
                    List<String> blanks = new ArrayList<>();
                    while (j < lines.size() && lines.get(j).trim().isEmpty()) { blanks.add(lines.get(j)); j++; }
                    if (j < lines.size() && lines.get(j).trim().startsWith("move-result-object ")) {
                        String[] parts = lines.get(j).trim().split("\\s+");
                        String reg = parts[parts.length - 1];
                        String call = "invoke-static {" + reg + "}, Lcom/android/internal/util/bg/GamesPropsUtils;->setProps(Landroid/content/Context;)V";
                        out.addAll(blanks);
                        out.add(lines.get(j));
                        int k = j + 1;
                        while (k < lines.size() && lines.get(k).trim().isEmpty()) k++;
                        if (!(k < lines.size() && lines.get(k).trim().equals(call))) {
                            out.add("");
                            out.add("    " + call);
                            changed++;
                        }
                        i = j;
                    }
                }
            }
            if (changed > 0) {
                writeUtf8(at, String.join("\n", out) + "\n");
                recordPatch(at.getFileName().toString(), "GamesPropsUtils.setProps injetado (" + changed + ")");
            } else {
                recordSkip(at.getFileName().toString(), "sequencia createAppContext nao encontrada");
            }
        }
    }

    private void applyAndroidSystemFix() throws IOException {
        Path sv = workDir.resolve("services_unpacked");
        List<Path> targets = findByName(sv, "ActivityTaskManagerService$LocalService.smali");
        if (targets.isEmpty()) {
            recordSkip("ActivityTaskManagerService$LocalService.smali", "nao encontrado em services.jar");
            return;
        }
        String targetCall = "Landroid/os/Build;->isBuildConsistent()Z";
        for (Path tgt : targets) {
            List<String> lines = Files.readAllLines(tgt, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            int changed = 0;
            for (int i = 0; i < lines.size(); i++) {
                String ln = lines.get(i);
                out.add(ln);
                if (ln.contains(targetCall)) {
                    int j = i + 1;
                    while (j < lines.size() && lines.get(j).trim().isEmpty()) { out.add(lines.get(j)); j++; }
                    if (j < lines.size() && lines.get(j).trim().startsWith("move-result")) {
                        String move = lines.get(j);
                        String[] parts = move.trim().split("\\s+");
                        String reg = parts.length >= 2 ? parts[1] : "v2";
                        out.add(move);
                        int k = j + 1;
                        String nextNonEmpty = null;
                        while (k < lines.size()) {
                            if (!lines.get(k).trim().isEmpty()) { nextNonEmpty = lines.get(k).trim(); break; }
                            k++;
                        }
                        String expected = "const/4 " + reg + ", 0x1";
                        if (!expected.equals(nextNonEmpty)) {
                            out.add("    " + expected);
                            changed++;
                        }
                        i = j;
                    }
                }
            }
            if (changed > 0) {
                writeUtf8(tgt, String.join("\n", out) + "\n");
                recordPatch(tgt.getFileName().toString(), "isBuildConsistent ajustado (" + changed + ")");
            } else {
                recordSkip(tgt.getFileName().toString(), "padrao isBuildConsistent nao alterado");
            }
        }
    }

    private void applyDsvA16() throws IOException {
        List<Path> fwSmali = listSmaliDirs(workDir.resolve("framework_unpacked"));
        List<Path> svSmali = listSmaliDirs(workDir.resolve("services_unpacked"));
        List<Path> miSmali = listSmaliDirs(workDir.resolve("miui_services_unpacked"));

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

    private void patchPackageParser(List<Path> roots) throws IOException {
        Path tgt = findFirstByName(roots, "PackageParser.smali");
        if (tgt == null) { recordSkip("PackageParser.smali", "nao encontrado"); return; }
        List<String> lines = Files.readAllLines(tgt, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        boolean inCollect = false, inCommon = false;
        int changed = 0;
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith(".method") && s.contains("collectCertificates(") && s.endsWith("Z)V")) inCollect = true;
            else if (inCollect && s.startsWith(".end method")) inCollect = false;
            if (inCollect && s.contains("if-eqz p2")) { out.add("    const/4 v1, 0x1"); changed++; }

            if (s.startsWith(".method") && s.contains("parseBaseApkCommon(")) inCommon = true;
            else if (inCommon && s.startsWith(".end method")) inCommon = false;
            if (inCommon && s.contains("if-nez v14")) { out.add("    const/4 v14, 0x1"); changed++; }
            out.add(ln);
        }
        if (changed > 0) { writeUtf8(tgt, String.join("\n", out) + "\n"); recordPatch(tgt.getFileName().toString(), changed + " desvio(s)"); }
        else recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");

        Path tgt2 = findFirstByName(roots, "PackageParser$PackageParserException.smali");
        if (tgt2 != null) {
            List<String> l2 = Files.readAllLines(tgt2, StandardCharsets.UTF_8);
            List<String> o2 = new ArrayList<>();
            int c2 = 0;
            for (String ln : l2) {
                o2.add(ln);
                if (ln.contains("iput p1, p0, Landroid/content/pm/PackageParser$PackageParserException;->error:I")) {
                    o2.add("    const/4 p1, 0x0"); c2++;
                }
            }
            if (c2 > 0) { writeUtf8(tgt2, String.join("\n", o2) + "\n"); recordPatch(tgt2.getFileName().toString(), c2 + " erro(s)"); }
            else recordSkip(tgt2.getFileName().toString(), "sem padrao correspondente");
        }

        for (String fn : Arrays.asList("PackageParser$SigningDetails.smali", "SigningDetails.smali")) {
            Path tgt3 = findFirstByName(roots, fn);
            if (tgt3 == null) continue;
            String txt = readUtf8(tgt3), orig = txt;
            txt = txt.replaceAll("(?s)(\\.method[^\\n]*checkCapability[^\\n]*\\n).*?(\\.end method)", "$1    .registers 3\n    const/4 p0, 0x1\n    return p0\n$2");
            txt = txt.replaceAll("(?s)(\\.method[^\\n]*hasAncestorOrSelf[^\\n]*\\n).*?(\\.end method)", "$1    .registers 2\n    const/4 p0, 0x1\n    return p0\n$2");
            if (!txt.equals(orig)) { writeUtf8(tgt3, txt); recordPatch(tgt3.getFileName().toString(), "capabilities ajustadas"); }
            else recordSkip(tgt3.getFileName().toString(), "sem padrao correspondente");
        }
    }

    private void patchV2Verifier(List<Path> roots) throws IOException {
        Path tgt = findFirstByName(roots, "ApkSignatureSchemeV2Verifier.smali");
        if (tgt == null) { recordSkip("ApkSignatureSchemeV2Verifier.smali", "nao encontrado"); return; }
        List<String> lines = Files.readAllLines(tgt, StandardCharsets.UTF_8);
        boolean inM = false;
        int lastIdx = -1;
        for (int i = 0; i < lines.size(); i++) {
            String s = lines.get(i).trim();
            if (s.startsWith(".method") && s.contains("verifySigner(Ljava/nio/ByteBuffer;Ljava/util/Map;Ljava/security/cert/CertificateFactory;)")) inM = true;
            else if (inM && s.startsWith(".end method")) inM = false;
            if (inM && "move-result v0".equals(s)) lastIdx = i;
        }
        if (lastIdx >= 0) {
            lines.set(lastIdx, "    const/4 v0, 0x1");
            writeUtf8(tgt, String.join("\n", lines) + "\n");
            recordPatch(tgt.getFileName().toString(), "signer v2 forcado");
        } else recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
    }

    private void patchV3Verifier(List<Path> roots) throws IOException {
        Path tgt = findFirstByName(roots, "ApkSignatureSchemeV3Verifier.smali");
        if (tgt == null) { recordSkip("ApkSignatureSchemeV3Verifier.smali", "nao encontrado"); return; }
        List<String> lines = Files.readAllLines(tgt, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith(".method") && s.contains("verifySigner(Ljava/nio/ByteBuffer;Ljava/util/Map;Ljava/security/cert/CertificateFactory;)")) inM = true;
            else if (inM && s.startsWith(".end method")) inM = false;
            if (inM && "move-result v0".equals(s)) {
                int k = out.size() - 1;
                while (k >= 0 && out.get(k).trim().isEmpty()) k--;
                if (k >= 0 && out.get(k).trim().equals("invoke-static {v9, v3}, Ljava/security/MessageDigest;->isEqual([B[B)Z")) {
                    out.add("    const/4 v0, 0x1"); changed = true; continue;
                }
            }
            out.add(ln);
        }
        if (changed) { writeUtf8(tgt, String.join("\n", out) + "\n"); recordPatch(tgt.getFileName().toString(), "signer v3 forcado"); }
        else recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
    }

    private void patchApkSignatureVerifier(List<Path> roots) throws IOException {
        Path tgt = findFirstByName(roots, "ApkSignatureVerifier.smali");
        if (tgt == null) { recordSkip("ApkSignatureVerifier.smali", "nao encontrado"); return; }
        List<String> lines = Files.readAllLines(tgt, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith(".method") && s.contains("getMinimumSignatureSchemeVersionForTargetSdk")) {
                inM = true; out.add(ln); out.add("    .registers 1"); out.add("    const/4 v0, 0x0"); out.add("    return v0"); changed = true; continue;
            }
            if (inM && s.startsWith(".end method")) { out.add(ln); inM = false; continue; }
            if (inM) continue;
            if (s.startsWith("invoke-static {p0, p1, p3}, Landroid/util/apk/ApkSignatureVerifier;->verifyV1Signature(")) {
                out.add("    const p3, 0x0"); changed = true;
            }
            out.add(ln);
        }
        if (changed) { writeUtf8(tgt, String.join("\n", out) + "\n"); recordPatch(tgt.getFileName().toString(), "min scheme e v1"); }
        else recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
    }

    private void patchApkSigningBlockUtils(List<Path> roots) throws IOException {
        Path tgt = findFirstByName(roots, "ApkSigningBlockUtils.smali");
        if (tgt == null) { recordSkip("ApkSigningBlockUtils.smali", "nao encontrado"); return; }
        List<String> lines = Files.readAllLines(tgt, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith(".method") && s.contains("verifyIntegrityFor1MbChunkBasedAlgorithm")) inM = true;
            else if (inM && s.startsWith(".end method")) inM = false;
            if (inM && "move-result v7".equals(s)) { out.add("    const/4 v7, 0x1"); changed = true; continue; }
            out.add(ln);
        }
        if (changed) { writeUtf8(tgt, String.join("\n", out) + "\n"); recordPatch(tgt.getFileName().toString(), "integridade 1Mb"); }
        else recordSkip(tgt.getFileName().toString(), "sem padrao correspondente");
    }

    private void patchStrictJar(List<Path> roots) throws IOException {
        Path v = findFirstByName(roots, "StrictJarVerifier.smali");
        if (v != null) {
            List<String> lines = Files.readAllLines(v, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            boolean inM = false, changed = false;
            for (String ln : lines) {
                String s = ln.trim();
                if (s.startsWith(".method") && s.contains("verifyMessageDigest")) {
                    inM = true; out.add(ln); out.add("    .registers 2"); out.add("    const/4 v0, 0x1"); out.add("    return v0"); changed = true; continue;
                }
                if (inM && s.startsWith(".end method")) { out.add(ln); inM = false; continue; }
                if (inM) continue;
                out.add(ln);
            }
            if (changed) { writeUtf8(v, String.join("\n", out) + "\n"); recordPatch(v.getFileName().toString(), "digest liberado"); }
            else recordSkip(v.getFileName().toString(), "sem padrao correspondente");
        }

        Path f = findFirstByName(roots, "StrictJarFile.smali");
        if (f != null) {
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            boolean inM = false;
            int changed = 0;
            for (String ln : lines) {
                String s = ln.trim();
                if (s.startsWith(".method") && s.contains("<init>(Ljava/lang/String;Ljava/io/FileDescriptor;ZZ)V")) inM = true;
                else if (inM && s.startsWith(".end method")) inM = false;
                if (inM && ("if-eqz v6, :cond_56".equals(s) || ":cond_56".equals(s))) { changed++; continue; }
                out.add(ln);
            }
            if (changed > 0) { writeUtf8(f, String.join("\n", out) + "\n"); recordPatch(f.getFileName().toString(), changed + " linha(s)"); }
            else recordSkip(f.getFileName().toString(), "sem padrao correspondente");
        }

        Path p = findFirstByName(roots, "ParsingPackageUtils.smali");
        if (p != null) {
            List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            boolean inM = false, found = false, changed = false;
            for (String ln : lines) {
                String s = ln.trim();
                if (s.startsWith(".method") && s.contains("parseSharedUser")) inM = true;
                else if (inM && s.startsWith(".end method")) { inM = false; found = false; }
                if (inM && "if-eqz v4".equals(s) && !found) { found = true; changed = true; out.add("    const/4 v4, 0x0"); }
                out.add(ln);
            }
            if (changed) { writeUtf8(p, String.join("\n", out) + "\n"); recordPatch(p.getFileName().toString(), "parseSharedUser"); }
            else recordSkip(p.getFileName().toString(), "sem padrao correspondente");
        }
    }

    private void patchServices(List<Path> roots) throws IOException {
        Path f1 = findFirstByName(roots, "PackageManagerServiceUtils.smali");
        if (f1 != null) replaceMethodBody(f1, "checkDowngrade", "    .locals 0\n    return-void\n", "checkDowngrade neutralizado");

        Path f2 = findFirstByName(roots, "KeySetManagerService.smali");
        if (f2 != null) replaceMethodBody(f2, "shouldCheckUpgradeKeySetLocked", "    .locals 1\n    const/4 v0, 0x0\n    return v0\n", "shouldCheckUpgradeKeySetLocked -> false");

        Path f3 = findFirstByName(roots, "InstallPackageHelper.smali");
        if (f3 != null) {
            List<String> lines = Files.readAllLines(f3, StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            int changed = 0;
            for (int i = 0; i < lines.size(); i++) {
                String ln = lines.get(i);
                if (ln.trim().contains("if-eqz v12")) {
                    int j = i + 1;
                    while (j < lines.size() && lines.get(j).trim().isEmpty()) j++;
                    if (j < lines.size() && lines.get(j).trim().equals("invoke-interface {p1}, Lcom/android/server/pm/pkg/AndroidPackage;->isLeavingSharedUser()Z")) {
                        out.add("    const/4 v0, 0x1"); changed++;
                    }
                }
                out.add(ln);
            }
            if (changed > 0) { writeUtf8(f3, String.join("\n", out) + "\n"); recordPatch(f3.getFileName().toString(), changed + " checagem(ns)"); }
            else recordSkip(f3.getFileName().toString(), "sem padrao correspondente");
        }

        Path f4 = findFirstByName(roots, "ReconcilePackageUtils.smali");
        if (f4 != null) {
            String txt = readUtf8(f4);
            String upd = txt.replaceFirst("const/4 v0, 0x0", "const/4 v0, 0x1");
            if (!upd.equals(txt)) { writeUtf8(f4, upd); recordPatch(f4.getFileName().toString(), "reconcile ajustado"); }
            else recordSkip(f4.getFileName().toString(), "sem padrao correspondente");
        }
    }

    private void patchMiuiPmsImpl(List<Path> roots) throws IOException {
        Path f = findFirstByName(roots, "PackageManagerServiceImpl.smali");
        if (f == null) { recordSkip("PackageManagerServiceImpl.smali", "miui nao encontrado"); return; }
        List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith(".method") && s.contains("verifyIsolationViolation")) {
                inM = true; out.add(ln); out.add("    .registers 3\n    return-void"); changed = true; continue;
            }
            if (s.startsWith(".method") && s.contains("canBeUpdate(")) {
                inM = true; out.add(ln); out.add("    .registers 2\n    return-void"); changed = true; continue;
            }
            if (inM && s.startsWith(".end method")) { out.add(ln); inM = false; continue; }
            if (inM) continue;
            out.add(ln);
        }
        if (changed) { writeUtf8(f, String.join("\n", out) + "\n"); recordPatch(f.getFileName().toString(), "bloqueios MIUI"); }
        else recordSkip(f.getFileName().toString(), "sem padrao correspondente");
    }

    private void replaceMethodBody(Path file, String methodNeedle, String body, String detail) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        boolean inM = false, changed = false;
        for (String ln : lines) {
            String s = ln.trim();
            if (s.startsWith(".method") && s.contains(methodNeedle)) { inM = true; out.add(ln); out.add(body.stripTrailing()); changed = true; continue; }
            if (inM && s.startsWith(".end method")) { out.add(ln); inM = false; continue; }
            if (inM) continue;
            out.add(ln);
        }
        if (changed) { writeUtf8(file, String.join("\n", out) + "\n"); recordPatch(file.getFileName().toString(), detail); }
        else recordSkip(file.getFileName().toString(), "sem padrao correspondente");
    }

    private void applyFixNotifDelay() throws IOException {
        List<Path> pkSmali = listSmaliDirs(workDir.resolve("powerkeeper_unpacked"));
        if (pkSmali.isEmpty()) {
            recordSkip("GmsObserver.smali", "powerkeeper_unpacked ou smali nao encontrado");
        } else {
            List<Path> gmsTargets = findAllInRoots(pkSmali, "GmsObserver.smali", "");
            if (gmsTargets.isEmpty()) {
                recordSkip("GmsObserver.smali", "nao encontrado em PowerKeeper.apk");
            } else {
                Pattern mPat = Pattern.compile("(^[ \\t]*\\.method[^\\r\\n]*\\bnotifyFrameworkGmsNetworkChanged\\(Z\\)V\\b[^\\r\\n]*\\r?\\n)(.*?)(^[ \\t]*\\.end method\\b)", Pattern.MULTILINE | Pattern.DOTALL);
                Pattern pairPat = Pattern.compile("([ \\t]*)const/4\\s+v0,\\s*0x1\\s*\\r?\\n(?:[ \\t]*\\r?\\n)*([ \\t]*)xor-int/2addr\\s+p1,\\s*v0");
                for (Path tgt : gmsTargets) {
                    String txt = readUtf8(tgt);
                    Matcher m = mPat.matcher(txt);
                    if (!m.find()) { recordSkip(tgt.getFileName().toString(), "metodo notifyFrameworkGmsNetworkChanged nao encontrado"); continue; }
                    Matcher pm = pairPat.matcher(m.group(2));
                    int cnt = 0;
                    StringBuffer sb = new StringBuffer();
                    while (pm.find()) {
                        pm.appendReplacement(sb, Matcher.quoteReplacement(pm.group(1) + "const/4 p1, 0x0\n\n" + pm.group(1) + "const/4 v0, 0x1"));
                        cnt++;
                    }
                    pm.appendTail(sb);
                    if (cnt > 0) {
                        writeUtf8(tgt, txt.substring(0, m.start(2)) + sb + txt.substring(m.end(2)));
                        recordPatch(tgt.getFileName().toString(), "notifyFrameworkGmsNetworkChanged ajustado (" + cnt + ")");
                    } else recordSkip(tgt.getFileName().toString(), "sequencia nao encontrada");
                }
            }
        }

        List<Path> miSmali = listSmaliDirs(workDir.resolve("miui_services_unpacked"));
        if (miSmali.isEmpty()) {
            recordSkip("miui-services.jar", "miui_services_unpacked ou smali nao encontrado");
        } else {
            patchIntlPairs(miSmali, "BroadcastQueueModernStubImpl.smali", Arrays.asList(
                new String[]{"sget-boolean v0, Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z", "const/4 v1, 0x0", "const/4 v0, 0x1"},
                new String[]{"sget-boolean v0, Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z", "if-nez v0, :cond_30", "const/4 v0, 0x1"},
                new String[]{"sget-boolean v2, Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z", "if-eqz v2, :cond_37", "const/4 v2, 0x1"},
                new String[]{"sget-boolean v0, Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z", "if-nez v0, :cond_161", "const/4 v0, 0x1"}
            ));
            patchIntlPairs(miSmali, "ProcessManagerService.smali", Collections.singletonList(
                new String[]{"sget-boolean v0, Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z", "const/4 v2, 0x0", "const/4 v0, 0x1"}
            ));
            patchIntlAfter(miSmali, "ProcessSceneCleaner.smali", Arrays.asList(
                new String[]{"sget-boolean v4, Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z", "const/4 v4, 0x1"},
                new String[]{"sget-boolean v2, Lmiui/os/Build;->IS_INTERNATIONAL_BUILD:Z", "const/4 v2, 0x1"}
            ));
        }

        List<Path> uiSmali = listSmaliDirs(workDir.resolve("miui_systemui_unpacked"));
        if (uiSmali.isEmpty()) {
            recordSkip("MiuiSystemUI.apk", "miui_systemui_unpacked ou smali nao encontrado");
        } else {
            List<Path> nuTargets = findAllInRoots(uiSmali, "NotificationUtil.smali", "");
            if (nuTargets.isEmpty()) {
                recordSkip("NotificationUtil.smali", "nao encontrado em MiuiSystemUI.apk");
            } else {
                Pattern mPat = Pattern.compile("(^[ \\t]*\\.method[^\\r\\n]*\\bisEmptySummary\\(Lcom/android/systemui/statusbar/notification/collection/NotificationEntry;\\)Z[^\\r\\n]*\\r?\\n)(.*?)(^[ \\t]*\\.end method\\b)", Pattern.MULTILINE | Pattern.DOTALL);
                Pattern v4Pat = Pattern.compile("^[ \\t]*sget-boolean\\s+v4,\\s*Lcom/miui/utils/configs/MiuiConfigs;->IS_INTERNATIONAL_BUILD:Z[ \\t]*$", Pattern.MULTILINE);
                for (Path tgt : nuTargets) {
                    String txt = readUtf8(tgt);
                    Matcher m = mPat.matcher(txt);
                    if (!m.find()) { recordSkip(tgt.getFileName().toString(), "isEmptySummary nao encontrado"); continue; }
                    Matcher vm = v4Pat.matcher(m.group(2));
                    int cnt = 0;
                    StringBuffer sb = new StringBuffer();
                    while (vm.find()) { vm.appendReplacement(sb, "    const/4 v4, 0x1"); cnt++; }
                    vm.appendTail(sb);
                    if (cnt > 0) {
                        writeUtf8(tgt, txt.substring(0, m.start(2)) + sb + txt.substring(m.end(2)));
                        recordPatch(tgt.getFileName().toString(), "isEmptySummary -> const/4 v4, 0x1 (" + cnt + ")");
                    } else recordSkip(tgt.getFileName().toString(), "IS_INTERNATIONAL_BUILD nao encontrado");
                }
            }

            List<Path> nsmTargets = findAllInRoots(uiSmali, "NotificationSettingsManager.smali", "com/miui/systemui/notification/");
            if (nsmTargets.isEmpty()) nsmTargets = findAllInRoots(uiSmali, "NotificationSettingsManager.smali", "");
            if (nsmTargets.isEmpty()) {
                recordSkip("NotificationSettingsManager.smali", "nao encontrado em MiuiSystemUI.apk");
            } else {
                Pattern v0Pat = Pattern.compile("^[ \\t]*sget-boolean\\s+v0,\\s*Lcom/miui/utils/configs/MiuiConfigs;->IS_INTERNATIONAL_BUILD:Z[ \\t]*$", Pattern.MULTILINE);
                for (Path tgt : nsmTargets) {
                    String txt = readUtf8(tgt);
                    Matcher vm = v0Pat.matcher(txt);
                    int cnt = 0;
                    StringBuffer sb = new StringBuffer();
                    while (vm.find()) { vm.appendReplacement(sb, "    const/4 v0, 0x1"); cnt++; }
                    vm.appendTail(sb);
                    if (cnt > 0) { writeUtf8(tgt, sb.toString()); recordPatch(tgt.getFileName().toString(), "IS_INTERNATIONAL_BUILD -> const/4 v0, 0x1 (" + cnt + ")"); }
                    else recordSkip(tgt.getFileName().toString(), "IS_INTERNATIONAL_BUILD nao encontrado");
                }
            }
        }
    }

    private void patchIntlPairs(List<Path> roots, String fileName, List<String[]> pairs) throws IOException {
        List<Path> targets = findAllInRoots(roots, fileName, "");
        if (targets.isEmpty()) { recordSkip(fileName, "nao encontrado"); return; }
        for (Path tgt : targets) {
            String txt = readUtf8(tgt);
            int total = 0;
            for (String[] pair : pairs) {
                Pattern p = Pattern.compile("(^[ \\t]*" + Pattern.quote(pair[0]) + "[ \\t]*\\r?\\n)((?:[ \\t]*\\r?\\n)*)(^[ \\t]*" + Pattern.quote(pair[1]) + "[ \\t]*)", Pattern.MULTILINE);
                Matcher m = p.matcher(txt);
                StringBuffer sb = new StringBuffer();
                while (m.find()) {
                    String gap = m.group(2);
                    if (gap.contains(pair[2]) || m.group(3).contains(pair[2])) { m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0))); continue; }
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + (gap.isEmpty() ? "\n\n" : gap) + "    " + pair[2] + "\n\n" + m.group(3)));
                    total++;
                }
                m.appendTail(sb);
                txt = sb.toString();
            }
            if (total > 0) { writeUtf8(tgt, txt); recordPatch(tgt.getFileName().toString(), total + " condicao(oes) ajustada(s)"); }
            else recordSkip(tgt.getFileName().toString(), "nenhum padrao correspondente");
        }
    }

    private void patchIntlAfter(List<Path> roots, String fileName, List<String[]> items) throws IOException {
        List<Path> targets = findAllInRoots(roots, fileName, "");
        if (targets.isEmpty()) { recordSkip(fileName, "nao encontrado"); return; }
        for (Path tgt : targets) {
            String txt = readUtf8(tgt);
            int total = 0;
            for (String[] item : items) {
                Pattern p = Pattern.compile("(^[ \\t]*" + Pattern.quote(item[0]) + "[ \\t]*\\r?\\n)((?:[ \\t]*\\r?\\n)*)(^[ \\t]*[^\\r\\n]*)", Pattern.MULTILINE);
                Matcher m = p.matcher(txt);
                StringBuffer sb = new StringBuffer();
                while (m.find()) {
                    String gap = m.group(2), tail = m.group(3);
                    if (gap.contains(item[1]) || tail.trim().equals(item[1])) { m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0))); continue; }
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + "\n    " + item[1] + "\n\n" + tail));
                    total++;
                }
                m.appendTail(sb);
                txt = sb.toString();
            }
            if (total > 0) { writeUtf8(tgt, txt); recordPatch(tgt.getFileName().toString(), total + " condicao(oes) ajustada(s)"); }
            else recordSkip(tgt.getFileName().toString(), "nenhum padrao correspondente");
        }
    }

    private List<Path> findByName(Path root, String name) throws IOException {
        if (!Files.isDirectory(root)) return Collections.emptyList();
        try (var stream = Files.walk(root)) {
            return stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().equals(name)).sorted().toList();
        }
    }

    private Path findFirstByName(List<Path> roots, String name) throws IOException {
        for (Path r : roots) {
            List<Path> found = findByName(r, name);
            if (!found.isEmpty()) return found.get(0);
        }
        return null;
    }

    private List<Path> findAllInRoots(List<Path> roots, String name, String pathContains) throws IOException {
        List<Path> out = new ArrayList<>();
        for (Path r : roots) {
            for (Path p : findByName(r, name)) {
                String norm = p.toString().replace("\\", "/");
                if (pathContains.isEmpty() || norm.contains(pathContains)) out.add(p);
            }
        }
        return out;
    }

    private void unzip(Path zipFile, Path destDir) throws IOException {
        deleteRecursive(destDir);
        Files.createDirectories(destDir);
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(Files.newInputStream(zipFile)))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                Path out = destDir.resolve(e.getName()).normalize();
                if (e.isDirectory()) Files.createDirectories(out);
                else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zis, out, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void repackAligned(Path sourceDir, Path outFile, boolean isApk) throws IOException {
        List<Path> files;
        try (var stream = Files.walk(sourceDir)) {
            files = stream.filter(Files::isRegularFile).sorted().toList();
        }
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(outFile)))) {
            for (Path f : files) {
                String rel = sourceDir.relativize(f).toString().replace("\\", "/");
                byte[] data = Files.readAllBytes(f);
                ZipEntry ze = new ZipEntry(rel);
                if (!isApk || "resources.arsc".equals(rel)) {
                    ze.setMethod(ZipEntry.STORED);
                    ze.setSize(data.length);
                    ze.setCompressedSize(data.length);
                    CRC32 crc = new CRC32();
                    crc.update(data);
                    ze.setCrc(crc.getValue());
                } else {
                    ze.setMethod(ZipEntry.DEFLATED);
                }
                zos.putNextEntry(ze);
                zos.write(data);
                zos.closeEntry();
            }
        }
    }

    private String readUtf8(Path p) throws IOException { return Files.readString(p, StandardCharsets.UTF_8); }
    private void writeUtf8(Path p, String s) throws IOException { Files.writeString(p, s, StandardCharsets.UTF_8); }

    private void deleteRecursive(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        }
    }
}
