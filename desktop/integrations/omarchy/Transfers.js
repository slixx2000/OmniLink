// File transfers as `gdbus monitor` prints the daemon's signals:
//   …Daemon1.TransferProgress ('<transfer id>', '<phone id>', uint64 5, uint64 10)
//   …Daemon1.TransferEnded ('<transfer id>', '<phone id>', true, '')
// Kept as { "'<transfer id>', '<phone id>'": { done, total, at } }. The
// transfer id may be the phone's choice, so the two ids are never taken
// apart. Tested in desktop/app/tests.

// An interrupted transfer can wait minutes for the phone to resume it,
// without a signal; one this quiet (ms) is not shown.
var QUIET = 10000

// The transfers after `line`, or null if it is not about a transfer.
function apply(line, transfers, now) {
  var progress = /Daemon1\.TransferProgress \((.*), uint64 (\d+), uint64 (\d+)\)$/.exec(line)
  var ended = progress ? null : /Daemon1\.TransferEnded \((.*)\)$/.exec(line)
  if (!progress && !ended) return null
  var next = {}
  for (var key in transfers)
    if (!ended || ended[1].indexOf(key + ", ") !== 0) next[key] = transfers[key]
  if (progress) next[progress[1]] = { done: Number(progress[2]), total: Number(progress[3]), at: now }
  return next
}

// The transfers heard of lately.
function live(transfers, now) {
  var next = {}
  for (var key in transfers) if (now - transfers[key].at < QUIET) next[key] = transfers[key]
  return next
}

// All of them as one: { count, done, total, fraction }, or null for none.
function sum(transfers) {
  var all = { count: 0, done: 0, total: 0, fraction: 0 }
  for (var key in transfers) {
    all.count += 1
    all.done += transfers[key].done
    all.total += transfers[key].total
  }
  if (all.count === 0) return null
  all.fraction = all.total > 0 ? Math.min(1, all.done / all.total) : 1
  return all
}

// "45% of 120 MB"
function describe(all) {
  var units = ["B", "kB", "MB", "GB", "TB"]
  var size = all.total
  var unit = 0
  while (size >= 999.5 && unit < units.length - 1) { size /= 1000; unit += 1 }
  var shown = unit > 0 && size < 9.95 ? size.toFixed(1) : size.toFixed(0)
  return Math.floor(all.fraction * 100) + "% of " + shown + " " + units[unit]
}
