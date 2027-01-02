import QtQuick
import QtQuick.Shapes
import Quickshell
import Quickshell.Io
import qs.Commons
import qs.Commons as Commons
import qs.Ui
import "Transfers.js" as Transfers

// OmniLink phone status: OmniLink's chameleon with the battery percent (and a
// bolt while charging) when a phone is connected, dimmed while a paired phone
// is out of reach, hidden when the daemon is not running. With nothing paired
// yet, or OmniLink itself not installed (this widget can come on its own from
// Omarchy's plugin marketplace), it is dimmed too and the popup is only the
// next step. While a phone controls this computer (remote input, 3.8) the bar
// shows it in the bar's active colour, as Omarchy's own remote-session and
// microphone indicators do, with a tooltip saying which phone; this works
// under Do Not Disturb, which files the daemon's notification away. The same
// goes while an agent task a phone started (4.7) is running. A click
// opens a popup in the style of Omarchy's own panels: the
// phone, its battery and clipboard sync, then the actions (pair a phone, send
// a link, send the last screenshot, ring the phone). Everything comes from `omnilinkd status`, which must be on the
// shell's PATH; `omarchy-shell omnilink.phone toggle` opens it too. While
// files move either way (4.1), a thin line under the bar's mark fills up, and
// the popup has the same with numbers. That line, the popup's and the battery's
// are the chameleon's tongue (4.8) unless the widget's "tongueMeters" is off.
// When a file from a phone has landed (7.5, the daemon's FileReceived), a
// file drops onto the bar's mark, the tongue catches it and the chameleon
// gulps, in about a second; not with Hyprland's animations off.
//
// Quickshell has no general D-Bus client, so `gdbus monitor` watches the
// daemon's signals and its bus name coming and going; every line it prints
// triggers a re-read, except file transfer progress, which is read from the
// line itself, and FileReceived, which only plays the arrival. A slow poll covers anything the monitor misses (and
// clipboard sync, which has no signal of its own); opening the popup re-reads.
Panel {
  id: root
  moduleName: "omnilink.phone"
  ipcTarget: "omnilink.phone"

  property var status: ({})
  readonly property string kind: status["class"] || "stopped"
  readonly property bool missing: kind === "missing"
  // Nothing to show yet: the popup is one step instead of a phone.
  readonly property bool fresh: missing || kind === "unpaired"
  readonly property bool charging: kind === "charging"
  readonly property string percentText: status.percentage === undefined
    ? "" : (charging ? "\u{f140b}" : "") + status.percentage + "%"
  readonly property var phones: status.phones || []
  // The phone the popup is about: the first connected one, else the first.
  readonly property var phone: {
    for (var i = 0; i < phones.length; i++) if (phones[i].connected) return phones[i]
    return phones.length > 0 ? phones[0] : null
  }
  readonly property var others: phones.filter(function(p) { return p !== root.phone })
  readonly property bool connected: !!phone && phone.connected
  // The phone moving the pointer here now, if any.
  readonly property var controller: {
    for (var i = 0; i < phones.length; i++) if (phones[i].controlling) return phones[i]
    return null
  }
  readonly property string controllingText: controller ? controller.name + " is controlling this computer" : ""
  // The phone whose agent task runs here now, if any.
  readonly property var tasker: {
    for (var i = 0; i < phones.length; i++) if (phones[i].agent_task) return phones[i]
    return null
  }
  readonly property string taskText: tasker ? tasker.name + " started an agent task" : ""
  // Phones looking at this computer's screens now (feature 7.7).
  readonly property string viewingText: phones.filter(function(p) { return p.viewing })
    .map(function(p) { return p.name + " is viewing this computer's screens" }).join("\n")
  // Phones whose microphone is a microphone here now (feature 5.2).
  readonly property string microphoneText: phones.filter(function(p) { return p.microphone || p.camera })
    .map(function(p) {
      var on = [p.camera ? "camera" : "", p.microphone ? "microphone" : ""].filter(function(t) { return t !== "" })
      return p.name + "'s " + on.join(" and ") + (on.length > 1 ? " are on" : " is on")
    }).join("\n")
  readonly property string activeText: [controllingText, viewingText, taskText, microphoneText].filter(function(t) { return t !== "" }).join("\n")

  // File transfers running now, and all of them as one (null for none).
  property var transfers: ({})
  readonly property var transfer: Transfers.sum(transfers)

  readonly property bool tongueMeters: setting("tongueMeters", true) !== false

  readonly property color foreground: bar ? bar.foreground : Commons.Color.foreground
  readonly property color urgent: bar ? bar.urgent : Commons.Color.urgent
  // Not Qt.darker, which makes a light theme's dark text stronger.
  readonly property color dim: Qt.alpha(foreground, 0.7)
  readonly property string fontFamily: bar ? bar.fontFamily : Style.font.family

  // Popup state: the keyboard cursor over the four actions, the link field,
  // and the last send's outcome.
  property bool cursorActive: false
  property int actionIndex: 0
  property bool linking: false
  property string linkResult: ""
  property bool linkFailed: false

  // Arrivals during the animation play it once more, however many there were.
  property bool arrivedAgain: false
  function arrive() {
    if (Style.reduceMotion) return
    if (arrival.running) arrivedAgain = true
    else arrival.start()
  }

  function refresh() {
    if (statusProc.running) settle.restart()
    else statusProc.running = true
  }

  // The shell keeps whatever a helper prints in memory, and a button waits for
  // its helper, so both have a limit: `bytes` of output (stdout for status,
  // the error for an action) and `seconds` to finish. SIGINT first, on which
  // omnilinkd cancels the transfer it waits for, then SIGKILL.
  function limited(seconds, bytes, output, command) {
    var pipe = output === "stdout" ? "2>/dev/null | head -c " + bytes : "2>&1 >/dev/null | head -c " + bytes + " >&2"
    return ["bash", "-o", "pipefail", "-c", "timeout -s INT -k 2 " + seconds + " \"$@\" " + pipe, "bash"].concat(command)
  }

  function stateText(p) {
    if (!p) return ""
    if (!p.connected) return "Not connected"
    return p.charging ? "Connected · charging" : "Connected"
  }

  function pair() {
    Quickshell.execDetached(["omarchy-launch-tui", "omnilinkd", "pair"])
    root.close()
  }

  function install() {
    Quickshell.execDetached(["xdg-open", "https://github.com/slixx2000/OmniLink#install"])
    root.close()
  }

  function startLink() {
    if (!connected) return
    linking = true
    linkResult = ""
    Qt.callLater(function() { if (panel.loadedContent) panel.loadedContent.linkField.forceActiveFocus() })
  }

  function stopLink() {
    linking = false
    if (panel.loadedContent) panel.loadedContent.forceActiveFocus()
  }

  function sendLink(url) {
    url = String(url || "").trim()
    if (url === "" || !connected || sendProc.running) return
    // The link can hold a private token, so it goes through stdin: any
    // process can read another's arguments.
    sendProc.link = url
    sendProc.stdinEnabled = true
    sendProc.command = limited(15, 4096, "stderr", ["omnilinkd", "send-link", "-", phone.id])
    sendProc.running = true
  }

  function sendScreenshot() {
    if (!connected || shotProc.running) return
    linking = false
    linkFailed = false
    linkResult = "Sending the last screenshot…"
    shotProc.command = limited(120, 4096, "stderr", ["omnilinkd", "send-screenshot", phone.id])
    shotProc.running = true
  }

  // `ring` returns once the daemon has sent RingPhone; the phone rings until
  // it is stopped there or 2 minutes pass.
  function ring() {
    if (!connected || ringProc.running) return
    linking = false
    ringProc.command = limited(15, 4096, "stderr", ["omnilinkd", "ring", phone.id])
    ringProc.running = true
  }

  // anyhow prints "Error: <message>" and then "Caused by:" and the causes;
  // make one line of them. The D-Bus error name adds nothing.
  function errorLine(text, fallback) {
    var lines = String(text || "").split("\n").map(function(l) { return l.trim() })
      .filter(function(l) { return l !== "" && l !== "Caused by:" })
    return lines.join(": ").replace(/^Error:\s*/, "").replace(/^.*InvalidArgs:\s*/, "") || fallback
  }

  function activateCursor() {
    if (missing) install()
    else if (actionIndex === 0) pair()
    else if (actionIndex === 1) startLink()
    else if (actionIndex === 2) sendScreenshot()
    else ring()
  }

  onOpenedChanged: if (opened) {
    cursorActive = false
    actionIndex = 0
    linking = false
    linkResult = ""
    if (panel.loadedContent) panel.loadedContent.linkField.text = ""
    refresh()
    Qt.callLater(function() { if (panel.loadedContent) panel.loadedContent.forceActiveFocus() })
  }

  Process {
    id: statusProc
    command: root.limited(10, 65536, "stdout", ["sh", "-c", "command -v omnilinkd >/dev/null || { echo '{\"class\":\"missing\"}'; exit; }; exec omnilinkd status"])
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
    id: sendProc
    property string link: ""
    // Whether what was sent is a web link at all, for the error below.
    property bool web: false
    stderr: StdioCollector { id: sendErrors; waitForEnd: true }
    onStarted: {
      web = /^https?:\/\//i.test(link)
      write(link + "\n")
      link = ""
      stdinEnabled = false
    }
    onExited: function(code) {
      root.linkFailed = code !== 0
      if (code === 0) {
        root.linkResult = "Sent to " + (root.phone ? root.phone.name : "the phone")
        if (panel.loadedContent) panel.loadedContent.linkField.text = ""
        root.stopLink()
      } else {
        var error = root.errorLine(sendErrors.text, "Could not send the link")
        // omnilinkd 0.3.0 and older take "-" for the link itself.
        if (web && error.indexOf("only http and https") >= 0) error = "Update OmniLink on this computer to send links from here"
        root.linkResult = error
      }
    }
  }

  // `send-screenshot` waits until the phone has the file (or refused it).
  Process {
    id: shotProc
    stderr: StdioCollector { id: shotErrors; waitForEnd: true }
    onExited: function(code) {
      root.linkFailed = code !== 0
      root.linkResult = code === 0
        ? "Screenshot sent to " + (root.phone ? root.phone.name : "the phone")
        : root.errorLine(shotErrors.text, "Could not send the screenshot")
    }
  }

  Process {
    id: ringProc
    stderr: StdioCollector { id: ringErrors; waitForEnd: true }
    onExited: function(code) {
      root.linkFailed = code !== 0
      root.linkResult = code === 0
        ? "Ringing " + (root.phone ? root.phone.name : "the phone") + "; stop it on the phone"
        : root.errorLine(ringErrors.text, "Could not ring the phone")
    }
  }

  Process {
    id: monitor
    // Runs as long as the widget, so only its lines are limited: SplitParser
    // holds a line until it ends. gdbus stays the process the shell stops, and
    // cut ends with it.
    command: ["bash", "-c", "exec gdbus monitor --session --dest dev.omnilink.Daemon > >(exec stdbuf -oL cut -b -4096)"]
    running: true
    stdout: SplitParser {
      onRead: function(line) {
        if (line.indexOf("Daemon1.FileReceived (") >= 0) {
          root.arrive()
          return
        }
        var next = Transfers.apply(line, root.transfers, Date.now())
        if (next) root.transfers = next
        else settle.restart()
      }
    }
    onExited: respawn.start()
  }

  Timer {
    id: respawn
    interval: 5000
    onTriggered: monitor.running = true
  }

  Timer {
    interval: 2000
    running: root.transfer !== null
    repeat: true
    onTriggered: root.transfers = Transfers.live(root.transfers, Date.now())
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

  visible: kind !== "stopped"
  implicitWidth: button.implicitWidth
  implicitHeight: button.implicitHeight

  // The mark is drawn here rather than through BarIconButton's iconComponent:
  // that fits an icon's longer side to the bar's icon size, which leaves a
  // wide mark like this one too small to read. Here it takes the icon height.
  WidgetButton {
    id: button
    anchors.fill: parent
    bar: root.bar
    text: ""
    hasVisualContent: true
    readonly property bool vertical: root.bar && root.bar.vertical
    fixedWidth: vertical ? -1 : barContent.width + Style.bar.iconSlot - Style.bar.iconSize
    fixedHeight: vertical ? Style.bar.iconSlot : -1
    dimmed: root.kind === "disconnected" || root.fresh
    active: root.activeText !== ""
    tooltipText: root.activeText
    onPressed: function(buttonCode) {
      if (buttonCode === Qt.LeftButton) root.toggle()
    }

    Row {
      id: barContent
      anchors.centerIn: parent
      spacing: Style.space(6)
      scale: button.pressScale

      Text {
        visible: text !== ""
        anchors.verticalCenter: parent.verticalCenter
        textFormat: Text.PlainText
        text: button.vertical ? "" : root.percentText
        color: button.active ? button.activeColor : button.foreground
        font.family: button.fontFamily
        font.pixelSize: Style.bar.iconFont
        renderType: Text.NativeRendering
      }

      Mark {
        id: barMark
        anchors.verticalCenter: parent.verticalCenter
        height: Style.bar.iconSize
        width: Math.round(height * 4 / 3)
        color: button.active ? button.activeColor : button.foreground
      }
    }

    NumberAnimation {
      id: arrival
      target: barMark
      property: "arrival"
      from: 0
      to: 1
      duration: 1000
      onFinished: if (root.arrivedAgain) {
        root.arrivedAgain = false
        arrival.start()
      }
    }

    // Under the content, so the bar's layout does not move. Omarchy marks an
    // open popup's widget with a line in the same place.
    TongueMeter {
      tongue: root.tongueMeters
      visible: root.transfer !== null && !root.opened
      anchors.horizontalCenter: parent.horizontalCenter
      anchors.bottom: parent.bottom
      anchors.bottomMargin: Style.space(2)
      width: button.vertical ? Style.bar.iconSize : barContent.width
      height: Math.max(2, Style.space(2))
      fraction: root.transfer ? root.transfer.fraction : 0
      color: button.active ? button.activeColor : button.foreground
    }
  }

  KeyboardPanel {
    id: panel
    anchorItem: button
    owner: root
    bar: root.bar
    open: root.opened
    focusTarget: panel.loadedContent
    contentWidth: panel.fittedContentWidth(Style.space(340))
    contentHeight: panel.fittedContentHeight(panel.loadedContentHeight)

    content: PanelKeyCatcher {
      id: keyCatcher
      property alias linkField: linkField
      anchors.fill: parent
      implicitHeight: column.implicitHeight
      blocked: linkField.activeFocus
      onMoveRequested: function(dx, dy) {
        if (!root.cursorActive) { root.cursorActive = true; return }
        // Two by two: left/right step one, up/down a row.
        var delta = dx !== 0 ? dx : dy * 2
        root.actionIndex = Math.max(0, Math.min(root.fresh ? 0 : 3, root.actionIndex + delta))
      }
      onActivateRequested: if (root.cursorActive) root.activateCursor()
      onCloseRequested: root.close()
      onTabRequested: function(direction) { root.switchPanel(direction) }

      Column {
        id: column
        anchors.left: parent.left
        anchors.right: parent.right
        anchors.top: parent.top
        spacing: Style.space(14)

        // ---------- State: the phone, its connection, its battery ----------
        PanelHero {
          width: parent.width
          title: root.phone ? root.phone.name : "OmniLink"
          meta: root.missing ? "Not installed on this computer" : root.fresh ? "No phone paired yet" : root.stateText(root.phone)
          foreground: root.foreground
          fontFamily: root.fontFamily
          iconOpacity: root.connected ? 1.0 : 0.45
          iconComponent: Component {
            Mark {
              implicitWidth: Math.round(implicitHeight * 4 / 3)
              implicitHeight: Style.font.display
              color: root.foreground
            }
          }
          trailingControl: Component {
            Text {
              textFormat: Text.PlainText
              visible: root.connected && root.phone.percentage !== null
              text: root.connected && root.phone.percentage !== null ? root.phone.percentage + "%" : ""
              color: root.foreground
              font.family: root.fontFamily
              font.pixelSize: Style.font.displayLarge
              font.bold: true
            }
          }
        }

        TongueMeter {
          visible: root.connected && root.phone.percentage !== null
          tongue: root.tongueMeters
          width: parent.width
          height: Style.space(4)
          fraction: visible ? root.phone.percentage / 100 : 0
          low: visible && root.phone.percentage <= 15 && !root.phone.charging
          color: low ? root.urgent : root.foreground
        }

        Text {
          textFormat: Text.PlainText
          visible: text !== ""
          width: parent.width
          text: root.activeText
          color: root.urgent
          font.family: root.fontFamily
          font.pixelSize: Style.font.bodySmall
          font.bold: true
          wrapMode: Text.WordWrap
        }

        Text {
          textFormat: Text.PlainText
          visible: root.fresh
          width: parent.width
          text: root.missing
            ? "This widget shows a phone linked by OmniLink, a free app for the phone and this computer. Install both, and it wakes up by itself."
            : "Open OmniLink on the phone, then pair it here by comparing a 6-digit code."
          color: root.dim
          font.family: root.fontFamily
          font.pixelSize: Style.font.bodySmall
          wrapMode: Text.WordWrap
        }

        Column {
          visible: !root.fresh
          width: parent.width
          spacing: Style.spacing.labelGap

          InfoPair {
            label: "Clipboard sync"
            value: root.connected ? (root.phone.clipboard ? "On" : "Off") : "—"
          }

          Repeater {
            model: root.others
            InfoPair {
              required property var modelData
              label: modelData.name
              value: !modelData.connected ? "Not connected"
                : modelData.percentage !== null ? modelData.percentage + "%" : "Connected"
            }
          }
        }

        Column {
          visible: root.transfer !== null
          width: parent.width
          spacing: Style.space(6)

          InfoPair {
            label: root.transfer && root.transfer.count > 1 ? root.transfer.count + " file transfers" : "File transfer"
            value: root.transfer ? Transfers.describe(root.transfer) : ""
          }
          TongueMeter {
            tongue: root.tongueMeters
            width: parent.width
            height: Style.space(tongue ? 24 : 4)
            fraction: root.transfer ? root.transfer.fraction : 0
            color: root.foreground
          }
        }

        PanelSeparator {
          foreground: root.foreground
        }

        // ---------- Actions ----------
        Action {
          visible: root.fresh
          width: parent.width
          index: 0
          icon: root.missing ? "send-link" : "pair"
          label: root.missing ? "Get OmniLink" : "Pair a phone"
          onClicked: root.missing ? root.install() : root.pair()
        }

        Grid {
          id: actionRow
          visible: !root.fresh
          width: parent.width
          columns: 2
          spacing: Style.space(6)
          readonly property real cellWidth: (width - spacing) / 2

          Action {
            index: 0
            icon: "pair"
            label: "Pair a phone"
            onClicked: root.pair()
          }

          Action {
            index: 1
            enabled: root.connected
            icon: "send-link"
            label: "Send a link"
            active: root.linking
            onClicked: root.linking ? root.stopLink() : root.startLink()
          }

          Action {
            index: 2
            enabled: root.connected && !shotProc.running
            icon: "send-screenshot"
            label: "Send screenshot"
            onClicked: root.sendScreenshot()
          }

          Action {
            index: 3
            enabled: root.connected && !ringProc.running
            icon: "ring"
            label: "Ring phone"
            onClicked: root.ring()
          }
        }

        TextField {
          id: linkField
          visible: root.linking
          width: parent.width
          placeholderText: "https://… then Enter"
          foreground: root.foreground
          font.family: root.fontFamily
          inputMethodHints: Qt.ImhUrlCharactersOnly | Qt.ImhNoAutoUppercase
          onAccepted: root.sendLink(text)
          Keys.onEscapePressed: root.stopLink()
        }

        Text {
          textFormat: Text.PlainText
          visible: root.linkResult !== ""
          width: parent.width
          text: root.linkResult
          color: root.linkFailed ? root.urgent : root.dim
          font.family: root.fontFamily
          font.pixelSize: Style.font.bodySmall
          wrapMode: Text.WordWrap
        }
      }
    }
  }

  // OmniLink's mark, the wire walker: a chameleon on a wire between two
  // nodes, from packages/icons (108-unit canvas), in one colour.
  component Mark: Item {
    id: mark
    property color color: Commons.Color.foreground
    // The art spans x 20.75-86 and y 31-80 of the canvas; fit that box.
    readonly property real fit: Math.min(width / 65.25, height / 49)

    // The arrival (7.5), from 0 to 1 in canvas units; at 0 and 1 none of it
    // shows. Until 0.4 a file falls from about the bar's top edge to `meet`,
    // the tongue shooting out from 0.28 to catch it; until 0.62 it reels the
    // file into the mouth; from 0.6 the chameleon gulps (a damped bounce).
    property real arrival: 0
    readonly property point mouth: Qt.point(84, 55)
    readonly property point meet: Qt.point(95, 24)
    function phase(from, to) { return Math.max(0, Math.min(1, (arrival - from) / (to - from))) }
    readonly property real reach: arrival < 0.4
      ? 1 - Math.pow(1 - phase(0.28, 0.4), 2) : 1 - Math.pow(phase(0.4, 0.62), 2)
    readonly property real tipX: mouth.x + (meet.x - mouth.x) * reach
    readonly property real tipY: mouth.y + (meet.y - mouth.y) * reach
    readonly property bool caught: arrival >= 0.4
    readonly property real fall: phase(0, 0.4)
    readonly property real fileX: caught ? tipX : meet.x
    readonly property real fileY: caught ? tipY : -14 + (meet.y + 14) * fall * fall
    readonly property real gulp: 1 + 0.14 * Math.sin(phase(0.6, 1) * 2 * Math.PI) * (1 - phase(0.6, 1))
    scale: gulp
    transformOrigin: Item.Bottom

    Shape {
      preferredRendererType: Shape.CurveRenderer
      transformOrigin: Item.TopLeft
      scale: mark.fit
      x: (mark.width - 65.25 * mark.fit) / 2 - 20.75 * mark.fit
      y: (mark.height - 49 * mark.fit) / 2 - 31 * mark.fit

      ShapePath {
        fillColor: "transparent"
        strokeColor: mark.color
        strokeWidth: 5
        capStyle: ShapePath.RoundCap
        PathSvg { path: "M31 75 H79" }
      }
      ShapePath {
        fillColor: mark.color
        strokeWidth: -1
        fillRule: ShapePath.OddEvenFill
        PathSvg {
          path: "M41 64 C40 48 50 39 61 41 L66 31 L86 51 L79 57 L72 62 C62 66 50 66 41 64 Z "
            + "M67.5 48.5 a5.5 5.5 0 1 0 11 0 a5.5 5.5 0 1 0 -11 0 Z"
        }
      }
      ShapePath {
        fillColor: mark.color
        strokeWidth: -1
        PathSvg {
          path: "M25 75 a5 5 0 1 0 10 0 a5 5 0 1 0 -10 0 Z M75 75 a5 5 0 1 0 10 0 a5 5 0 1 0 -10 0 Z "
            + "M71.7 48.5 a2.3 2.3 0 1 0 4.6 0 a2.3 2.3 0 1 0 -4.6 0 Z"
        }
      }
      ShapePath {
        fillColor: "transparent"
        strokeColor: mark.color
        strokeWidth: 4.5
        capStyle: ShapePath.RoundCap
        joinStyle: ShapePath.RoundJoin
        PathSvg {
          path: "M50 64 L46 69 L48 74 M68 63 L72 68 L70 74 "
            + "M43 60 C35 54 23 56 23 63.5 C23 69 31 70 33 65 C34.5 61.5 30.5 60 28.5 62.5"
        }
      }

      // The tongue, with the round tip of the tongue meters.
      Shape {
        visible: mark.reach > 0
        preferredRendererType: Shape.CurveRenderer
        ShapePath {
          fillColor: "transparent"
          strokeColor: mark.color
          strokeWidth: 3.5
          capStyle: ShapePath.RoundCap
          PathSvg { path: "M" + mark.mouth.x + " " + mark.mouth.y + " L" + mark.tipX + " " + mark.tipY }
        }
        ShapePath {
          fillColor: mark.color
          strokeWidth: -1
          PathSvg { path: "M" + (mark.tipX - 4) + " " + mark.tipY + " a4 4 0 1 0 8 0 a4 4 0 1 0 -8 0 Z" }
        }
      }

      // The file: a page with a folded corner, its foot on the tongue's tip,
      // tilted as it falls and shrinking into the mouth.
      Shape {
        visible: mark.arrival > 0 && mark.arrival < 0.62
        preferredRendererType: Shape.CurveRenderer
        x: mark.fileX
        y: mark.fileY
        rotation: mark.caught ? 0 : 20 * (1 - mark.fall)
        scale: 1 - 0.7 * mark.phase(0.4, 0.62)
        opacity: mark.phase(0, 0.08)
        ShapePath {
          fillColor: mark.color
          strokeWidth: -1
          PathSvg { path: "M-8 -22 H3 L8 -17 V-2 H-8 Z" }
        }
      }
    }
  }

  // Omarchy's Button takes only font icons, so this one draws its own content.
  component Action: Button {
    id: action
    property int index: 0
    property string icon: ""
    property string label: ""

    width: parent.cellWidth
    height: actionContent.implicitHeight + 2 * (Style.spacing.controlPaddingY + Style.space(4))
    opacity: enabled ? 1 : 0.45
    foreground: root.foreground
    bordered: true
    hasCursor: root.cursorActive && root.actionIndex === index
    onHovered: function(h) { if (h) { root.cursorActive = true; root.actionIndex = index } }

    Row {
      id: actionContent
      anchors.centerIn: parent
      spacing: Style.space(8)
      LineIcon {
        anchors.verticalCenter: parent.verticalCenter
        width: Math.round(Style.font.icon * 1.3)
        height: width
        name: action.icon
        color: root.foreground
      }
      Text {
        anchors.verticalCenter: parent.verticalCenter
        textFormat: Text.PlainText
        text: action.label
        color: root.foreground
        font.family: root.fontFamily
        font.pixelSize: Style.font.bodySmall
      }
    }
  }

  component InfoPair: Row {
    property string label: ""
    property string value: ""

    width: parent.width
    spacing: Style.space(8)

    Text {
      textFormat: Text.PlainText
      text: parent.label
      color: root.foreground
      opacity: 0.6
      font.family: root.fontFamily
      font.pixelSize: Style.font.bodySmall
    }
    Item { width: Math.max(0, parent.width - parent.children[0].implicitWidth - parent.children[2].implicitWidth - parent.spacing * 2); height: 1 }
    Text {
      textFormat: Text.PlainText
      text: parent.value
      color: root.foreground
      font.family: root.fontFamily
      font.pixelSize: Style.font.bodySmall
      elide: Text.ElideRight
    }
  }
}
