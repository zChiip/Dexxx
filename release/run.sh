#!/system/bin/sh
cd "$(dirname "$0")" || exit 1
DIR="$(pwd)"

if [ "$(id -u)" != "0" ]; then
  echo "ERROR: ROOT PERMISSION REQUIRED"
  exit 1
fi

if [ ! -f "$DIR/patcher.dex" ]; then
  echo "ERROR: patcher.dex not found"
  exit 1
fi

DALVIKVM="$(command -v dalvikvm64 || command -v dalvikvm)"
if [ -z "$DALVIKVM" ]; then
  echo "ERROR: dalvikvm not found"
  exit 1
fi

mkdir -p "$DIR/input" "$DIR/output" "$DIR/tmp"
export TMPDIR="$DIR/tmp"

map_choice() {
  case "$1" in
    1) echo "dsv16" ;;
    2) echo "sysfix" ;;
    3) echo "fpsprops" ;;
    4) echo "devicelevel" ;;
    5) echo "oneplus_clock" ;;
    6) echo "fix_notif_delay" ;;
    *) echo "" ;;
  esac
}

echo "============================================="
echo " DSV / HyperOS Patcher DEX (MT Manager)"
echo "============================================="
echo "1) dsv16           (framework, services, miui-services)"
echo "2) sysfix          (services.jar)"
echo "3) fpsprops        (framework.jar)"
echo "4) devicelevel     (MiuiBooster.jar)"
echo "5) oneplus_clock   (MiuiSystemUI.apk)"
echo "6) fix_notif_delay (PowerKeeper, miui-services, MiuiSystemUI)"
echo "A) Todas as 6 opcoes"
echo "============================================="
printf "Escolha (ex: 2 4 5 ou 1,6 ou A): "
read -r SEL

SEL_CLEAN="$(printf '%s' "$SEL" | tr ',' ' ' | tr '[:upper:]' '[:lower:]')"
MODES=""

if [ "$SEL_CLEAN" = "a" ] || [ "$SEL_CLEAN" = "all" ]; then
  MODES="dsv16 sysfix fpsprops devicelevel oneplus_clock fix_notif_delay"
else
  for tok in $SEL_CLEAN; do
    m="$(map_choice "$tok")"
    if [ -z "$m" ]; then
      echo "ERROR: opcao invalida: $tok"
      exit 1
    fi
    case " $MODES " in
      *" $m "*) ;;
      *) MODES="$MODES $m" ;;
    esac
  done
fi

: > "$DIR/output/patch.log"
FAILED=0

for MODE in $MODES; do
  echo ""
  echo ">>> Executando: $MODE"
  "$DALVIKVM" -Xmx1536m -cp "$DIR/patcher.dex" Main \
    --mode "$MODE" \
    --android-version 16 \
    --base "$DIR" \
    --input "$DIR/input" \
    --output "$DIR/output" \
    --fps-dir "$DIR/assets_fps" \
    2>&1 | tee -a "$DIR/output/patch.log"

  RC=${PIPESTATUS:-0}
  if [ "$RC" -ne 0 ] || grep -q "^ERROR:" "$DIR/output/patch.log" 2>/dev/null; then
    echo "ERROR: falhou em $MODE"
    FAILED=1
  fi
done

rm -rf "$DIR/tmp"

if [ "$FAILED" -ne 0 ]; then
  echo "Concluido com erro(s). Confira output/patch.log"
  exit 1
fi

echo "Concluido! Arquivos em: $DIR/output"
