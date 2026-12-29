<!-- Copyright 2026 Courville Software -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Issue 2105 · Stale SMB paths and split TV series

[Issue #2105](https://github.com/nova-video-player/aos-AVP/issues/2105) reports
two symptoms on Nova 6.6.16, Android 11. The screenshots show an inaccessible
copy under `mmc` and a working copy under `Harddisk`. The text describes the
opposite direction. Either direction exercises the same two independent scans.
The report includes no logs, so the lifecycle timing and exact settings action
remain unconfirmed.

## How a moved file can survive a scan

[NetworkAutoRefresh](../src/com/archos/mediaprovider/video/NetworkAutoRefresh.java)
queues each selected indexed folder independently. Discovering a file on the
destination share cannot establish that the source copy was removed. The
source scan needs a successful directory listing and a complete set of previous
rows to compare against it. See [network scanning](SCANNING.md#6-failure-and-recovery-matrix).

Before the fix, [NetworkScannerServiceVideo](../src/com/archos/mediaprovider/video/NetworkScannerServiceVideo.java)
kept pending batch scans alive in `onStop`, but `performScan` stopped reading
`files_scanned` as soon as the process left the foreground. Traversal continued.
Missing files outside that partial snapshot escaped deletion and unchanged
files could be inserted again.

There is a second failure that can outlast the background scan.
[VideoOpenHelper](../src/com/archos/mediaprovider/video/VideoOpenHelper.java)
allows several `files_scanned` rows for a path. The corresponding `files._data`
is unique with conflict handling set to `IGNORE`. Only one row owns that path
in the library. Its `remote_id` equals the scan row ID plus `SCANNED_ID_OFFSET`.
Deleting that scan row also deletes the library entry and its associated state.
The old prescan map retained just one candidate per key, so a successful scan
could delete a redundant row and leave the visible stale copy behind.

### Observations before the fix

These probes used Android 11 Robolectric, the Nova provider and SQLite triggers,
and simulated SMB listings. Both roots were reachable.

| Sequence | Observed library state |
| --- | --- |
| Scan both roots in the foreground after a move | Only the destination remained. |
| Scan the destination, background Nova, scan the empty source | Both paths remained visible. |
| Repeat the source scan in the foreground | The old path disappeared. |
| Scan an existing file twice in the background, then remove it | Three scan rows represented one path. Three successful empty foreground scans were needed to remove the visible copy. |

### Required behavior

- Read the entire prescan for an accepted scan. Abort reconciliation if the
  provider cannot supply the snapshot.
- Keep every path-based scan row eligible for reconciliation. When the file
  still exists, retain the row linked to that path in `files`, including its
  playback and scraper state. When absent, remove all copies in one scan
  using the existing bounded transactions.
- Preserve all candidates under a failed listing and leave an unresolved root
  untouched, as required by [#2069](https://github.com/nova-video-player/aos-AVP/issues/2069).
  Preserve UPnP's separate identity and cross-folder rules.
- Never infer a move from equal titles or sizes across shares. Both copies may
  be legitimate. No cross-share playback state transfer is implied.

### Encoded paths and duplicate ownership

The first repair preferred the library owner within each lookup map but always
accepted an exact URI match before considering the decoded URI. Tests reproduced
loss of the bookmark and movie link with an encoded owner and a decoded
duplicate, and with the encodings reversed.

The scanner now compares both candidates. An empty record left by an ignored
insert has no Nova file ID. It remains eligible for cleanup and cannot satisfy
a file lookup. If all records are empty, a successful listing recreates the
library entry. An update of the URI alone would leave the file ID and media
type unset.

SQLite can also store both URI spellings as distinct library entries. A
probe listing both `One%20Movie.mkv` and `One Movie.mkv` as raw URI suffixes
showed that always choosing the row with a bookmark could collapse both
entries and move that bookmark. The same collision could prevent a newly
listed file from being inserted.

The scanner now waits until traversal ends before reusing a row under a
different spelling. If both spellings appear, each keeps its exact row or
gets a new one. A failed listing also protects the original row. Only when
one spelling is listed and the other is absent does a row with saved state
take precedence over a plain entry. Ties use the lower scan
ID. The scanner defers the surviving row's path change until the conflicting
path has been freed. Otherwise the unique constraint can silently ignore the
update. The scanner does not merge conflicting bookmarks or metadata.

## Why a metadata refresh can split a series

The TV **Re-scan** action refreshes selected folders. Its subsequent automatic
scrape normally targets only unidentified files. **Rescrape all** also refreshes
known episodes. A successfully imported NFO takes precedence over online
identification. See [scraping](SCRAPE.md#manual-whole-show-refresh).

The video view exposes two different identities.

| Column | Movie | Episode |
| --- | --- | --- |
| `online_id` | Movie ID | Series ID |
| `video_online_id` | Movie ID | Episode ID |

Before the fix, [AutoScrapeService](../src/com/archos/mediascraper/AutoScrapeService.java)
passed `video_online_id` to [ShowScraper4](../src/com/archos/mediascraper/xml/ShowScraper4.java)
as a series ID. A database probe with one series (42) and 20 episodes
(5001–5020) produced 20 distinct series lookup IDs. If one of those numbers
identifies an unrelated series with a matching season and episode, the refresh
can save a different show. This happens after initial identification and does
not require a change in filename, search ranking or language.

Known episodes must use the stored series ID and their own season and episode
numbers. A failed season request can return a placeholder with a generated
episode title. Checking the title alone would allow that placeholder to
overwrite previously saved details. The refresh now requires a successful
response for the requested series and skips an invalid or missing series ID.
Already incorrect series IDs cannot be repaired reliably from those IDs alone.

### Refresh accounting and episode numbers

Returning a null result left the episode out of both worker totals. One
permanent miss then caused **Rescrape all** to process the entire library
four times. The worker now receives a result without tags. Missing IDs,
absent episodes and mismatched series return `NOT_FOUND`. Failed lookups
retain their original status and any reported cause.

For known episodes, [ShowIdTvSearch](../src/com/archos/mediascraper/themoviedb3/ShowIdTvSearch.java)
and [ShowIdSeasonSearch](../src/com/archos/mediascraper/themoviedb3/ShowIdSeasonSearch.java)
report timeouts, connection failures and HTTP 5xx responses as `ERROR_PARSER`.
The worker counts that episode as attempted and keeps its metadata. These
failures do not trigger another pass. The worker's separate retry handling
for `ERROR`, `ERROR_NETWORK` and `ERROR_NO_NETWORK` does not apply here.

On a fresh season starting at episode 27, a request for stored episode 30
was converted to 56 if 56 also existed. Fresh and cached seasons now check
the exact key first. Only an absent episode number triggers the relative
numbering fallback. Local episode 4 can still resolve to absolute episode 30.

A legacy NFO's untyped `<id>` does not identify the provider. Nova itself
has written TMDb IDs in that field. If the sidecar disappears and only the
number remains, a different provider's ID cannot be distinguished reliably.
The refresh does not reinterpret or migrate legacy NFO IDs.

## Regression coverage

- [NetworkScanReconciliationTest](../test/java/com/archos/mediaprovider/video/NetworkScanReconciliationTest.java)
  covers a background move, a failed listing followed by a successful empty
  listing and a duplicate path whose library owner has neither the lowest
  nor the highest scan ID. It checks both URI encodings, two distinct files
  listed in either order, a second file added later, recovery of empty records,
  background subtitle associations and the bookmark and movie ID after cleanup.
- [KnownEpisodeRefreshTest](../test/java/com/archos/mediascraper/KnownEpisodeRefreshTest.java)
  queries the video view with the service's projection and records the lookup
  for each of 20 episodes. It also checks missing and invalid IDs, failed
  responses and a response for a different series.
- [AutoScrapeTraktTest](../test/java/com/archos/mediascraper/AutoScrapeTraktTest.java)
  runs the full refresh worker with a movie, an unavailable series and a
  series without an ID. The movie and valid series ID are requested once each.
- [ManualShowRefreshTest](../test/java/com/archos/mediascraper/xml/ManualShowRefreshTest.java)
  checks both stored and relative episode numbers on fresh and cached seasons.

## SMB verification

A separate Android 11 Robolectric probe used real SMB connections to temporary
loopback servers, with a file named `One Movie.mkv` and two shares. The probe
scanned `mmc`, moved the file to `Harddisk` and scanned both shares in the
background. It then moved the file back and rescanned in the foreground.
Each pass left exactly one scan row and one visible library row at the
expected URI. The test passed with jcifs-ng
against Impacket and SMBj against go-smb2. The latter fixture needed one
initial SMB negotiation credit. The clients used different servers because
jcifs-ng could not establish a session with the Go fixture.

The probe then added a file named `One%20Movie.mkv` beside `One Movie.mkv`.
Both clients escaped the literal percent sign, producing `One%2520Movie.mkv`
in the URI. Both IDs stayed stable across four scans and only the intended
file carried the bookmark. The raw `%20` collision reproduced with simulated
listings. Neither current SMB client produced that ambiguous URI pair.

### Checks on the reporter's device

1. Select both SMB shortcuts for global rescanning. Move a test file in each
   direction and check the visible paths after both scans finish. Repeat while
   backgrounding Nova between the two scans.
2. Verify that a failed source listing preserves the previous entries. Restore
   access and confirm that one successful scan removes all stale paths.
3. Use a known series without local NFO overrides. Compare series IDs, episode
   numbers and grouping before and after **Rescrape all**. Check **Re-scan**
   separately. Record the exact action and any listing failures if it recurs.

The probes establish the database and scanner behavior. They do not establish
which action the reporter selected or reproduce the reporter's SMB server or
live TMDb responses.
