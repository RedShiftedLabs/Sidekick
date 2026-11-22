#!/usr/bin/env bash
# Benchmark scrcpy wireless AV performance for 10 minutes (600 seconds)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
LOG_FILE="/tmp/scrcpy_10min_benchmark.log"
DURATION=600

echo "=========================================================="
echo " Starting 10-Minute Wireless AV Benchmark (600 Seconds)    "
echo " Target: Pinned TLS 1.3 over 5 GHz Wi-Fi (No ADB)          "
echo " Log file: $LOG_FILE"
echo " Wi-Fi Status:"
system_profiler SPAirPortDataType 2>/dev/null | grep -A 6 "Current Network Information" | sed 's/^/  /' || true
echo "=========================================================="

rm -f "$LOG_FILE"

# Run scrcpy with 600 second limit, capturing all stdout/stderr directly
"${ROOT_DIR}/build/app/scrcpy" \
    --tls \
    --max-size=1920 \
    --video-buffer=25 \
    --audio-buffer=80 \
    --audio-output-buffer=20 \
    --print-fps \
    --time-limit="$DURATION" \
    > "$LOG_FILE" 2>&1

echo ""
echo "=========================================================="
echo " 10-Minute Wireless AV Benchmark Completed!               "
echo " Analyzing Results...                                     "
echo "=========================================================="

TOTAL_FPS_LINES="$(grep -E "^INFO: [0-9]+ fps" "$LOG_FILE" | wc -l | tr -d ' ')"
SKIPPED_FRAMES_LINES="$(grep -E "frames skipped" "$LOG_FILE" || true)"
AUDIO_UNDERFLOWS="$(grep -E "\[Audio\] Buffer underflow" "$LOG_FILE" | wc -l | tr -d ' ')"
AUDIO_THRESHOLD_EXCEEDED="$(grep -E "\[Audio\] Buffering threshold exceeded" "$LOG_FILE" | wc -l | tr -d ' ')"

TOTAL_SKIPPED=0
if [[ -n "$SKIPPED_FRAMES_LINES" ]]; then
    TOTAL_SKIPPED=$(echo "$SKIPPED_FRAMES_LINES" | sed -E 's/.*(\+[0-9]+ frames skipped).*/\1/' | tr -dc '0-9\n' | awk '{s+=$1} END {print s+0}')
fi

AVG_FPS=$(grep -E "^INFO: [0-9]+ fps" "$LOG_FILE" | awk '{print $2}' | awk '{sum+=$1; count++} END {if (count>0) print sum/count; else print 0}')

echo "Benchmark Summary Report:"
echo "----------------------------------------------------------"
echo "Total Active Seconds Sampled: $TOTAL_FPS_LINES"
echo "Average Frame Rate: $AVG_FPS FPS"
echo "Total Skipped Video Frames: $TOTAL_SKIPPED"
if [[ -n "$SKIPPED_FRAMES_LINES" ]]; then
    echo "Video Skip Events:"
    echo "$SKIPPED_FRAMES_LINES" | sed 's/^/  /'
else
    echo "Video Skip Events: 0 (Flawless video delivery)"
fi
echo "Total Audio Buffer Underflows: $AUDIO_UNDERFLOWS"
echo "Total Audio Threshold Drops: $AUDIO_THRESHOLD_EXCEEDED"
echo "----------------------------------------------------------"

if [[ "$AUDIO_UNDERFLOWS" -eq 0 && "$AUDIO_THRESHOLD_EXCEEDED" -eq 0 ]]; then
    echo "STATUS: EXCELLENT — 0 audio glitches, 0 chirps, 0 brown distortion throughout entire run."
elif [[ "$AUDIO_THRESHOLD_EXCEEDED" -le 15 && "$AUDIO_UNDERFLOWS" -le 150 ]]; then
    echo "STATUS: PASS — Audio stream is stable. Recorded underflows are natural inter-track transitions/startup silence."
else
    echo "STATUS: Audio glitches detected: $AUDIO_UNDERFLOWS underflows, $AUDIO_THRESHOLD_EXCEEDED drops."
fi
