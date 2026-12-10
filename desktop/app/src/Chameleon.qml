import QtQuick

// Feature 4.11: the mark as animated ASCII art. The same drawing and timings
// as the phone app's ui/Chameleon.kt; change both together. Decorative. A
// change of `color` sweeps across it left to right.
// ponytail: no reduced-motion signal on the Linux desktop is read; the motion
// is small (an eye, a tongue). Hyprland's animations:enabled is the closest
// one if it is ever needed.
Item {
  id: chameleon
  // "idle", "searching", "found" or "asleep".
  property string mood: "idle"
  property color color: theme.accentText
  property int pixelSize: 13
  property var pose: ({ eye: 0, closed: false, tongue: 0, z: 0 })
  property color from
  property real progress: 1

  implicitWidth: art.implicitWidth
  implicitHeight: art.implicitHeight
  Accessible.ignored: true

  readonly property var tongues: ["", "-", "~-", "~~~", "~~~~*"]
  readonly property var zs: ["", "  z", "  z Z", "  z Z z"]

  function drawing(p) {
    var lines = [
      "           /`." + zs[p.z],
      "      .--~'   `.",
      "    .'" + " ".repeat(6 + p.eye) + (p.closed ? "(-)" : "(o)") + " ".repeat(1 - p.eye) + "`.",
      "   /             _>" + tongues[p.tongue],
      "  |   ._____.--''",
      " (@)-' /|     |\\",
      "o======''=====''======o"
    ]
    return lines.map(function(l) { return l.padEnd(24) }).join("\n")
  }

  function pose_(eye, closed, tongue, z) { return { eye: eye || 0, closed: !!closed, tongue: tongue || 0, z: z || 0 } }

  // Poses and how long each shows (ms); the first is the still one.
  function timeline(mood) {
    var blink = pose_(0, true)
    var flick = [[pose_(0, false, 1), 60], [pose_(0, false, 2), 60], [pose_(0, false, 3), 60], [pose_(0, false, 4), 60],
                 [pose_(0, false, 4), 280], [pose_(0, false, 3), 50], [pose_(0, false, 2), 50], [pose_(0, false, 1), 50]]
    switch (mood) {
    case "searching":
      return [[pose_(), 1100], [pose_(-1), 900], [pose_(), 400], [pose_(1), 900], [blink, 140], [pose_(), 700]]
        .concat(flick, [[pose_(1), 700], [pose_(), 500], [pose_(-1), 700]])
    case "found":
      return [[pose_(1), 500]].concat(flick, [[pose_(), 3000], [blink, 150]])
    case "asleep":
      return [[pose_(0, true, 0, 0), 700], [pose_(0, true, 0, 1), 700], [pose_(0, true, 0, 2), 700],
              [pose_(0, true, 0, 3), 700], [pose_(0, true), 1200]]
    default:
      return [[pose_(), 3800], [blink, 150], [pose_(), 2600], [blink, 120], [pose_(), 110], [blink, 120]]
    }
  }

  property int step: 0
  readonly property var frames: timeline(mood)
  onFramesChanged: { step = 0; pose = frames[0][0]; ticker.interval = frames[0][1]; ticker.restart() }
  Timer {
    id: ticker
    running: chameleon.visible
    repeat: false
    onTriggered: {
      chameleon.step = (chameleon.step + 1) % chameleon.frames.length
      chameleon.pose = chameleon.frames[chameleon.step][0]
      interval = chameleon.frames[chameleon.step][1]
      restart()
    }
  }

  Component.onCompleted: { from = color; pose = frames[0][0]; ticker.interval = frames[0][1] }
  onColorChanged: sweep.restart()
  NumberAnimation {
    id: sweep
    target: chameleon; property: "progress"; from: 0; to: 1; duration: 700
    onFinished: chameleon.from = chameleon.color
  }

  Text {
    id: art
    text: chameleon.drawing(chameleon.pose)
    textFormat: Text.PlainText
    color: chameleon.from
    font.family: theme.mono
    font.pixelSize: chameleon.pixelSize
    font.features: { "liga": 0, "calt": 0 }
  }
  // The new colour, uncovered left to right.
  Item {
    width: art.width * chameleon.progress
    height: art.height
    clip: true
    Text {
      text: art.text
      textFormat: Text.PlainText
      color: chameleon.color
      font: art.font
    }
  }
}
