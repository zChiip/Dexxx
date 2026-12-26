#!/system/bin/sh

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DEX_FILE="$SCRIPT_DIR/patcher.dex"

if [ ! -f "$DEX_FILE" ]; then
    echo "\033[31;1m[ERRO]\033[0m Arquivo patcher.dex nao encontrado em: $SCRIPT_DIR"
    exit 1
fi

WORK_BASE="$SCRIPT_DIR"
mkdir -p "$WORK_BASE/input" "$WORK_BASE/fps" "$WORK_BASE/output" 2>/dev/null

FPS_TARGET="$WORK_BASE/fps/Phone_GamesPropsUtils.smali"
if [ ! -f "$FPS_TARGET" ]; then
    if command -v unzip >/dev/null 2>&1; then
        unzip -p "$DEX_FILE" "assets/fps/Phone_GamesPropsUtils.smali" > "$FPS_TARGET" 2>/dev/null || rm -f "$FPS_TARGET"
    elif command -v python3 >/dev/null 2>&1; then
        python3 - "$DEX_FILE" "$FPS_TARGET" <<'EOF' 2>/dev/null || rm -f "$FPS_TARGET"
import sys, zipfile
dex_path, out_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(dex_path) as zf:
    data = zf.read("assets/fps/Phone_GamesPropsUtils.smali")
with open(out_path, "wb") as f:
    f.write(data)
EOF
    fi
fi

# smali.dex vem ANTES de baksmali.dex para evitar conflito em org.jf.dexlib2.AccessFlags
CP="$DEX_FILE"
for extra in "$SCRIPT_DIR/smali.dex" "$SCRIPT_DIR/baksmali.dex" "$SCRIPT_DIR/libs/smali.jar" "$SCRIPT_DIR/libs/baksmali.jar"; do
    if [ -f "$extra" ]; then
        CP="$CP:$extra"
    fi
done

run_dex() {
    mode="$1"
    title="$2"
    clear
    echo "\033[32;1m====================================================\033[0m"
    echo "  $title"
    echo "  Pasta base: $WORK_BASE"
    echo "\033[32;1m====================================================\033[0m"
    echo

    if command -v dalvikvm >/dev/null 2>&1; then
        dalvikvm -Xmx1536m -cp "$CP" Main "$mode" "$WORK_BASE"
    elif [ -x "/system/bin/dalvikvm64" ]; then
        /system/bin/dalvikvm64 -Xmx1536m -cp "$CP" Main "$mode" "$WORK_BASE"
    elif [ -x "/system/bin/dalvikvm" ]; then
        /system/bin/dalvikvm -Xmx1536m -cp "$CP" Main "$mode" "$WORK_BASE"
    elif command -v app_process >/dev/null 2>&1; then
        CLASSPATH="$CP" app_process / Main "$mode" "$WORK_BASE"
    else
        echo "\033[31;1m[ERRO]\033[0m dalvikvm/app_process nao encontrado neste sistema."
        return 1
    fi

    echo
    printf "Pressione Enter para voltar ao menu..."
    read dummy
}

while true; do
    clear
    echo "\033[32;1m"
    echo "               MENU PRINCIPAL"
    echo "          MT Manager Native Patcher"
    echo "        ------------------------------"
    echo "\033[37;1m"
    echo "  1) DSV disable signature verification Android 16/17"
    echo "  2) Correcao Internal Error Android System"
    echo "  3) Spoof Games unlock Graficos e FPS"
    echo "  4) Unlock DeviceLevel (v:1,c:3,g:3)"
    echo "  5) Adicionar relogio OnePlus"
    echo "  0) Sair"
    echo
    printf "  Digite o numero correspondente a acao desejada: "
    read REPLY

    case "$REPLY" in
        1) run_dex "dsv16" "DSV disable signature verification Android 16 e 17" ;;
        2) run_dex "sysfix" "Correcao Internal Error Android System" ;;
        3) run_dex "fpsprops" "Spoof Games unlock Graficos e FPS" ;;
        4) run_dex "devicelevel" "Unlock DeviceLevel (v:1,c:3,g:3)" ;;
        5) run_dex "oneplus_clock" "Adicionar relogio OnePlus" ;;
        0) clear; exit 0 ;;
        *)
            echo
            echo "\033[31;1m  Digite um numero valido correspondente as opcoes do menu.\033[0m"
            sleep 1
            ;;
    esac
done
