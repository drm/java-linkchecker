#!/usr/bin/env bash
## Unit tests, then three crawls of the sample sites. The redis-backed tests and the crawls need a redis at
## REDIS_HOST:REDIS_PORT (default localhost:6379); the unit tests skip themselves when there is none.
PORT=8000

ROOT="$(cd $(dirname "$0") && pwd)"
set -e -u

export REDIS_HOST="${REDIS_HOST:-localhost}"
export REDIS_PORT="${REDIS_PORT:-6379}"
export SERVER_PID=""

_kill() {
	if [ -n "$SERVER_PID" ]; then
		kill "$SERVER_PID" 2>/dev/null || true
		wait "$SERVER_PID" 2>/dev/null || true
		SERVER_PID=""
	fi
}
trap _kill EXIT

_serve() {
	_kill
	python3 -m http.server --bind 127.0.0.1 --directory "$1" "$PORT" >/dev/null 2>&1 &
	SERVER_PID="$!"
	while ! nc -z 127.0.0.1 "$PORT"; do
		sleep .2
	done
	echo "serving $1 at http://localhost:$PORT/"
}

_crawl() {
	java -cp '.:lib/*:bin' nl.melp.linkchecker.LinkChecker --redis-host="$REDIS_HOST" --redis-port="$REDIS_PORT" --threads=4 "$@"
}

cd "$ROOT"
./build.sh >/dev/null
java -cp 'lib/*:lib/test/*:bin:bin-test' org.junit.runner.JUnitCore nl.melp.linkchecker.FetcherTest nl.melp.linkchecker.LinkCheckerTest nl.melp.linkchecker.RunConfigTest nl.melp.linkchecker.URIResolverTest

_serve resources/sample-2/with-broken-1
_crawl --reset "http://localhost:$PORT/" --report --follow-from-local

_serve resources/sample-2/with-broken-2
_crawl --reset "http://localhost:$PORT/" --report --follow-from-local

_serve resources/sample-2/all-fixed
_crawl --recheck "http://localhost:$PORT/" --report --report-all --follow-from-local
