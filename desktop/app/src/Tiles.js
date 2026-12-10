// The phone page's quick actions, laid out by the user like the phone app's
// (QuickActions.kt): one page of four columns, each tile wide (two columns)
// or compact (one). Pure, so tests/omnilink_tests.cpp runs it in a QJSEngine.

var actions = [
  { key: "ring", icon: "ring", title: "Ring phone", toggle: true },
  { key: "file", icon: "send-file", title: "Send a file" },
  { key: "screenshot", icon: "send-screenshot", title: "Send screenshot" },
  { key: "link", icon: "send-link", title: "Send a link" },
  { key: "sms", icon: "sms", title: "Send an SMS" },
  { key: "photos", icon: "photos", title: "Browse photos" },
  { key: "presence", icon: "presence-lock", title: "Presence lock", toggle: true },
  { key: "remote", icon: "remote-input", title: "Remote input", toggle: true },
  { key: "agent", icon: "agent-tasks", title: "Agent tasks", toggle: true }
]

var DEFAULT = "ring:w,file:w,screenshot:w,photos:w"

function action(key) {
  for (var i = 0; i < actions.length; i++) if (actions[i].key === key) return actions[i]
  return null
}

// "ring:w,photos:c" -> [{ key, wide }]; "" is the default and "none" no tiles.
// Unknown or repeated keys are skipped (another version wrote them).
function parse(saved) {
  if (saved === "" || saved === undefined || saved === null) saved = DEFAULT
  if (saved === "none") return []
  var tiles = [], seen = {}
  saved.split(",").forEach(function(item) {
    var key = item.split(":")[0]
    if (!action(key) || seen[key]) return
    seen[key] = true
    tiles.push({ key: key, wide: item.split(":")[1] !== "c" })
  })
  return tiles
}

function format(tiles) {
  if (tiles.length === 0) return "none"
  return tiles.map(function(t) { return t.key + (t.wide ? ":w" : ":c") }).join(",")
}

function move(tiles, from, to) {
  if (from < 0 || to < 0 || from >= tiles.length || to >= tiles.length) return tiles
  var copy = tiles.slice()
  copy.splice(to, 0, copy.splice(from, 1)[0])
  return copy
}

function add(tiles, key) {
  if (!action(key) || tiles.some(function(t) { return t.key === key })) return tiles
  return tiles.concat([{ key: key, wide: true }])
}

function remove(tiles, key) {
  return tiles.filter(function(t) { return t.key !== key })
}

function resize(tiles, key) {
  return tiles.map(function(t) { return t.key === key ? { key: t.key, wide: !t.wide } : t })
}

function unused(tiles) {
  return actions.filter(function(a) { return !tiles.some(function(t) { return t.key === a.key }) })
}
