#!/bin/sh
# gradle-retry.sh — retry transient Maven Central / Gradle Plugin Portal
# failures (HTTP 429 rate limits, 5xx server errors, network timeouts) during
# Docker image builds so a single flaky registry hiccup does not fail the build.
# Deterministic failures (Kotlin compilation errors, HTTP 404, missing symbols)
# fail fast on the first attempt with the original exit code.
#
# Usage: gradle-retry.sh <command> [args...]
#
# Environment:
#   GRADLE_RETRY_MAX_ATTEMPTS        Maximum attempts (default: 3, must be >= 1)
#   GRADLE_RETRY_BASE_SLEEP_SECONDS  Linear backoff base seconds (sleep = attempt * base,
#                                    default: 10; 0 is allowed for fast tests)

set -u

if [ "$#" -eq 0 ]; then
    echo "usage: gradle-retry.sh <command> [args...]" >&2
    exit 2
fi

max_attempts=${GRADLE_RETRY_MAX_ATTEMPTS:-3}
case "$max_attempts" in
    *[!0-9]*)
        echo "gradle-retry: GRADLE_RETRY_MAX_ATTEMPTS must be a positive integer (got '$max_attempts')" >&2
        exit 2
        ;;
esac
if [ "$max_attempts" -lt 1 ]; then
    echo "gradle-retry: GRADLE_RETRY_MAX_ATTEMPTS must be >= 1 (got '$max_attempts')" >&2
    exit 2
fi

base_sleep=${GRADLE_RETRY_BASE_SLEEP_SECONDS:-10}
case "$base_sleep" in
    *[!0-9]*)
        echo "gradle-retry: GRADLE_RETRY_BASE_SLEEP_SECONDS must be a non-negative integer (got '$base_sleep')" >&2
        exit 2
        ;;
esac

log_file=$(mktemp) || {
    echo "gradle-retry: failed to create temporary log file" >&2
    exit 1
}

cleanup() {
    rm -f "$log_file"
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

# Transient registry / network failures worth retrying: HTTP 429 rate limits,
# HTTP 5xx server errors, connection resets and timeouts, DNS and TLS glitches.
transient_pattern='Received status code (429|5[0-9][0-9])|Too Many Requests|Service Unavailable|Bad Gateway|Gateway Time-?out|Read timed out|Connect timed out|Connection reset|Connection timed out|SocketTimeoutException|UnknownHostException|Temporary failure in name resolution|Premature end of Content-Length|Remote host terminated the handshake'

attempt=1
while [ "$attempt" -le "$max_attempts" ]; do
    # Capture combined stdout+stderr to a temp file so the exit status is not
    # masked by a pipe (POSIX sh has no pipefail), then replay the log so
    # Docker build output always shows the full Gradle output.
    "$@" >"$log_file" 2>&1
    status=$?
    cat "$log_file"

    if [ "$status" -eq 0 ]; then
        exit 0
    fi

    if ! grep -Eq "$transient_pattern" "$log_file"; then
        # Compilation errors, 404s and other deterministic failures will not
        # heal on retry: fail fast with the exact original exit code.
        exit "$status"
    fi

    if [ "$attempt" -lt "$max_attempts" ]; then
        sleep_secs=$((attempt * base_sleep))
        echo "gradle-retry: transient failure detected (attempt $attempt/$max_attempts, exit $status), retrying in ${sleep_secs}s..." >&2
        if [ "$sleep_secs" -gt 0 ]; then
            sleep "$sleep_secs"
        fi
        # Drop the previous attempt's output before the next capture.
        : >"$log_file"
    else
        exit "$status"
    fi

    attempt=$((attempt + 1))
done

# Unreachable: every iteration either exits or sleeps and continues.
exit 1