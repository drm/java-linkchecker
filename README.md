# Simple but efficient HTTP link checker

## Project goal

To be able to run a production grade link checker on your own website 

* Avoiding dead links to other websites;
* Checking the integrity of your own website's pages.

The aim is to be efficient, highly performant, resumable and distributable.

The project was used successfully on websites with up to 300K links. 

## Usage

```text
./build.sh
java -cp 'lib/*:bin/*.jar' nl.melp.linkchecker.LinkChecker
    [--redis-host=HOST]
    [--redis-port=PORT]
    [--redis-db=N]
    [--redis-prefix=PREFIX]
    [--threads=N]
    [--delay-ms=N]
    [--max-urls=N]
    [--max-referers=N]
    [--external-referers]
    [--user-agent=STRING]
    [--recheck-delay=SECONDS]
    [--reset|--resume|--recheck]
    [--report|--report-all]
    [--follow-local|--follow-from-local|--no-follow]
    [--recheck-only-errors|--no-recheck]
    [--ignore=PATTERN1[,PATTERN2...] [--ignore=PATTERN3...]]
    [--include=PATTERN1[,PATTERN2...] [--include=PATTERN3...]]
    [--ignore-ssl-errors]
    http://localhost/
    https://localhost/
```

### Available flags and options:

| Flag | Description |
| ------------- | ------------- |
| `--threads=N`  | Configure number of threads to use. There will be running 1 master thread, 1 logger thread and N worker threads (default 40). |
| `--delay-ms=N` | Sleep N ms before every request (default 0). |
| `--max-urls=N` | Stop queueing new URLs once N are queued, which bounds the crawl of a site with an unbounded URL space (default: no limit). The run logs a warning when the cap is hit. |
| `--max-referers=N` | Keep at most N referring pages per link (default 20). Referers are only kept for links that are broken, redirected or not yet checked, unless `--external-referers` is given. |
| `--external-referers` | Also keep the referring pages of every external link that works (a link to a host that is not a start URL's), and write them to `report.referers` with `--report`. Costs redis: about 170 bytes per kept referer while crawling and 130 in the report hash (a 1,000-page site with 600 external links: +1 MB in redis, no measurable change of the JVM's footprint). |
| `--user-agent=STRING` | The `User-Agent` header of every request (default `java-linkchecker (+https://github.com/drm/java-linkchecker)`). The value is taken whole, commas included. Sites such as Wikipedia refuse a generic agent: give a name, version and contact. |
| `--recheck-delay=SECONDS` | After the crawl, wait SECONDS and fetch every URL that failed with no response, 403, 408, 429 or 5xx once more; a URL that then answers 2xx or 3xx gets that status (and, for a local page, its links are crawled). Default 0: no re-check. |
| `--redis-host=HOST` | Configure HOST as the Redis host. |
| `--redis-port=PORT` | Configure PORT as the Redis port |
| `--redis-db=N` | `SELECT` database N after connecting (default 0). |
| `--redis-prefix=PREFIX` | Prefix of every key the checker writes (default `nl.melp.linkchecker.LinkChecker`). |
| `--follow-local` | Only local links to that local* domain are followed |
| `--follow-from-local` | Only follow links that are mentioned on the local* domain. This means that the link checker only spans over multiple hosts *once*. |
| `--no-follow` | No links are followed. This is typically useful in combination with the `--recheck` flag |
| `--recheck` | Reset the status for each of the previously failed URLs, and recheck the pages they are mentioned on. |
| `--no-recheck` | Don't do recheck, even if url's are marked as "processing". |
| `--reset` | Start with a clean slate |
| `--resume` | Resume a previously stopped session. |
| `--report` | When done, write a report to stdout and to reporting keys in Redis. |
| `--report-all` | Also report working links. By default, only errors (status 0 or >= 400) and redirects (3xx) are reported |
| `--ignore-ssl-errors` | Accept any certificate. |

### Exit codes

0 when every queued URL got a status. 3 when a fetch died with an unexpected exception or URLs were left
without a status, so that a caller does not mistake a partial crawl for a clean one; the report is still
written. A JVM that runs out of memory should be started with `-XX:+ExitOnOutOfMemoryError`, since a
worker thread that dies of it cannot record anything.

## Redis keys

Everything lives under the prefix (`P` below, `--redis-prefix`):

| Key | Type | Content |
| --- | --- | --- |
| `P.urls` | zset | every queued URL, in discovery order |
| `P.statuses` | hash | URL => HTTP status as a decimal string; 0 for a connection failure |
| `P.redirects` | hash | URL => the absolute `Location` of a 3xx response |
| `P.reasons` | hash | URL => why it failed, where that is known: `certificate` (no response because the TLS certificate was refused: expired, self-signed, wrong host) or `bot-check` (a 403, 429 or 503 that is a bot-check page: `cf-mitigated: challenge`, `x-amzn-waf-action`, or a known challenge or captcha page in the first 32 KiB of the body) |
| `P.reverseLinks:<url>` | set | the pages linking to `<url>`, kept only while `<url>` is unchecked, broken or redirected (or external, with `--external-referers`), and capped by `--max-referers` |
| `P.invalidUrls:<url>` | set | the unparseable hrefs found on page `<url>` |
| `P.timestamps` | hash | `start`/`resume` and `stop` as ISO-8601 UTC |
| `P.report.statuses` | hash | with `--report`: URL => status of every reported link, and `0` for every invalid href |
| `P.report.referers` | hash | with `--report`: URL => newline-joined referring pages; with `--external-referers` also for working external links, which are not in `report.statuses` |
| `P.report.reasons` | hash | with `--report`: URL => the `reasons` entry of each reported link that has one |
| `P.report.invalid` | hash | with `--report`: page => newline-joined invalid hrefs |

*) The start URLs passed in the command line will be considered "local
domains". This means that with the flags `--follow-from-local`, pages
read from domains that are part of the arguments list are considered
"local" pages and every link mentioned on that page will be followed.
Similarly, if the `--follow-local` flag is passed, only links on the
same domain as the domains mentioned in these start urls are followed.

Note that this way you can actually allow multiple domains to be checked,
by specifying multiple start urls on different domains. 

## Resuming state
All status data is stored in Maps and Sets which are persisted in
[Redis](https://www.redis.org). This means that you can resume a previously
started session with different options. If you were crawling a website with the
`--follow-local` or `--follow-from-local` flags, you must pass the start url as
a parameter, so that will be considered a local domain. Note that this doesn't
mean that the start URL gets visited again, because the status for that URL is
already in memory and therefore will not be checked again.

## Running redis
You can easily start Redis using [the official Docker
repo](https://hub.docker.com/_/redis) or install it on your host system. You
won't need further configuration.

## Issues?
Please report them at github.com/drm/java-linkchecker

# Copyright
(c) 2019-2020 Gerard van Helden
