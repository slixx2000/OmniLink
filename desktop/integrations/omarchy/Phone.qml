import QtQuick
import Quickshell
import Quickshell.Io
import qs.Commons
import qs.Ui

// OmniLink phone status: a phone glyph with the battery percent (and a bolt
// while charging) when a phone is connected, dimmed while a paired phone is
// out of reach, hidden when the daemon is not running or nothing is paired.
// Everything comes from `omnilinkd status`, which must be on the shell's PATH.
//
// Quickshell has no general D-Bus client, so `gdbus monitor` watches the
// daemon's signals and its bus name coming and going; every line it prints
// triggers a re-read. A slow poll covers anything the monitor misses.
BarWidget {
  id: root
  moduleName: "omnilink.phone"

  property var status: ({})
  readonly property string kind: status["class"] || "stopped"
  readonly property bool charging: kind === "charging"
  readonly property string percentText: status.percentage === undefined
    ? "" : (charging ? "\u{f140b}" : "") + status.percentage + "%"

  function refresh() {
    if (statusProc.running) settle.restart()
    else statusProc.running = true
  }

  Process {
    id: statusProc
    command: ["omnilinkd", "status"]
    stdout: StdioCollector {
      waitForEnd: true
      onStreamFinished: {
        try {
          root.status = JSON.parse(text)
        } catch (e) {
          root.status = ({})
        }
      }
    }
  }

  Process {
    id: monitor
    command: ["gdbus", "monitor", "--session", "--dest", "dev.omnilink.Daemon"]
    running: true
    stdout: SplitParser {
      onRead: settle.restart()
    }
    onExited: respawn.start()
  }

  Timer {
    id: respawn
    interval: 5000
    onTriggered: monitor.running = true
  }

  // A disconnect sends DevicesChanged and BatteryChanged back to back; read
  // once after the burst.
  Timer {
    id: settle
    interval: 150
    onTriggered: root.refresh()
  }

  Timer {
    interval: 60000
    running: true
    repeat: true
    triggeredOnStart: true
    onTriggered: root.refresh()
  }

  visible: kind === "connected" || kind === "charging" || kind === "disconnected"
  implicitWidth: button.implicitWidth
  implicitHeight: button.implicitHeight

  TextMetrics {
    id: labelMetrics
    font.family: button.fontFamily
    font.pixelSize: button.fontSize
    text: button.labelText
  }

  BarIconButton {
    id: button
    anchors.fill: parent
    bar: root.bar
    text: "\u{f011c}"
    labelText: root.vertical ? "" : root.percentText
    slotSize: Style.bar.iconSlot + (labelText !== "" ? labelMetrics.advanceWidth + Style.space(4) : 0)
    dimmed: root.kind === "disconnected"
    pressable: false
    tooltipText: root.status.tooltip || ""
  }
}
