import QtCore
import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Material
import QtQuick.Layouts

ApplicationWindow {
  id: win
  width: 980
  height: 680
  minimumWidth: 760
  minimumHeight: 520
  visible: true
  title: "OmniLink"
  color: theme.background

  Material.theme: theme.light ? Material.Light : Material.Dark
  Material.accent: theme.accent
  Material.primary: theme.accent
  Material.background: theme.background
  Material.foreground: theme.text
  Material.roundedScale: theme.radius

  // phones, phone (one phone's detail), pair, plugins, settings, about.
  property string page: "phones"
  property string phoneId: ""
  property bool helpVisible: false
  // SMS sent from this window: never written to disk.
  property var smsLog: []
  property alias tongueMeters: settings.tongueMeters
  property alias tiles: settings.tiles

  // This window's own settings; everything else is the daemon's.
  Settings {
    id: settings
    location: StandardPaths.writableLocation(StandardPaths.GenericConfigLocation) + "/omnilink/app.conf"
    property bool tongueMeters: true
    property string tiles: "" // the phone page's quick actions (Tiles.js)
  }

  readonly property var pages: [
    { key: "phones", icon: "phones", label: qsTr("Phones") },
    { key: "pair", icon: "pair", label: qsTr("Pair a phone") },
    { key: "plugins", icon: "plugins", label: qsTr("Plugins") },
    { key: "settings", icon: "settings", label: qsTr("Settings") },
    { key: "about", icon: "about", label: qsTr("About") },
  ]

  function go(key) { page = key; helpVisible = false }
  function open(id) { phoneId = id; page = "phone" }
  function section(key) { return key === "phone" || key === "photos" ? "phones" : key }

  // 64 hex digits as 16 groups of four, two lines of eight.
  function fingerprint(id) {
    var groups = String(id || "").match(/.{1,4}/g) || []
    return groups.slice(0, 8).join(" ") + (groups.length > 8 ? "\n" + groups.slice(8).join(" ") : "")
  }

  Shortcut { sequence: "?"; context: Qt.ApplicationShortcut; onActivated: win.helpVisible = !win.helpVisible }
  Shortcut { sequences: ["Q", StandardKey.Quit]; context: Qt.ApplicationShortcut; onActivated: Qt.quit() }
  Shortcut {
    sequence: "Escape"
    context: Qt.ApplicationShortcut
    // In the pairing prompt, Esc is the safe answer: reject.
    onActivated: {
      if (daemon.request.requestId !== undefined && !daemon.request.answered) daemon.answerPairing(false)
      else if (win.helpVisible) win.helpVisible = false
      else if (win.page === "photos") win.go("phone")
      else if (win.page === "phone") win.go("phones")
    }
  }
  Shortcut { sequence: "1"; context: Qt.ApplicationShortcut; onActivated: win.go("phones") }
  Shortcut { sequence: "2"; context: Qt.ApplicationShortcut; onActivated: win.go("pair") }
  Shortcut { sequence: "3"; context: Qt.ApplicationShortcut; onActivated: win.go("plugins") }
  Shortcut { sequence: "4"; context: Qt.ApplicationShortcut; onActivated: win.go("settings") }
  Shortcut { sequence: "5"; context: Qt.ApplicationShortcut; onActivated: win.go("about") }

  RowLayout {
    anchors.fill: parent
    spacing: 0

    // ---------- Sidebar ----------
    Rectangle {
      Layout.fillHeight: true
      Layout.preferredWidth: 232
      color: theme.background

      Rectangle {
        anchors.right: parent.right
        width: 1
        height: parent.height
        color: theme.line
      }

      ColumnLayout {
        anchors.fill: parent
        anchors.margins: 20
        spacing: 4

        RowLayout {
          Layout.bottomMargin: 28
          Layout.topMargin: 8
          Layout.leftMargin: 8
          spacing: 12
          Mark { implicitWidth: 36; implicitHeight: 27 }
          Mono { text: "OmniLink"; font.pixelSize: 18; font.bold: true }
        }

        Repeater {
          model: win.pages
          delegate: AbstractButton {
            id: entry
            required property var modelData
            required property int index
            readonly property bool current: win.section(win.page) === modelData.key
            Layout.fillWidth: true
            implicitHeight: 40
            hoverEnabled: true
            onClicked: win.go(modelData.key)

            background: Rectangle {
              radius: Math.min(6, theme.radius)
              color: entry.current ? Qt.alpha(theme.accent, 0.14) : entry.hovered ? Qt.alpha(theme.line, 0.5) : "transparent"
              border.color: entry.visualFocus ? theme.text : entry.current ? theme.accent : "transparent"
            }
            contentItem: RowLayout {
              spacing: 12
              LineIcon {
                Layout.leftMargin: 12
                name: entry.modelData.icon
                color: entry.current ? theme.accentText : theme.dim
              }
              Mono {
                Layout.fillWidth: true
                text: entry.modelData.label
                color: entry.current ? theme.text : theme.dim
              }
              // The key that opens this page.
              Mono {
                Layout.rightMargin: 12
                text: entry.index + 1
                color: entry.current ? theme.accentText : theme.dim
                opacity: entry.current ? 1 : 0.6
                font.pixelSize: 12
              }
            }
            HoverHandler { cursorShape: Qt.PointingHandCursor }
          }
        }

        Item { Layout.fillHeight: true }

        Mono {
          Layout.leftMargin: 8
          text: daemon.running ? "● " + qsTr("daemon running") : "● " + qsTr("daemon stopped")
          color: daemon.running ? theme.dim : theme.error
          font.pixelSize: 12
        }
        Mono {
          Layout.leftMargin: 8
          Layout.bottomMargin: 4
          text: qsTr("? shortcuts")
          color: theme.dim
          opacity: 0.7
          font.pixelSize: 12
        }
      }
    }

    // ---------- Content ----------
    ScrollView {
      id: scroller
      Layout.fillWidth: true
      Layout.fillHeight: true
      contentWidth: availableWidth

      Item {
        width: scroller.availableWidth
        implicitHeight: content.implicitHeight + 88

        Loader {
          id: content
          width: Math.min(parent.width - 96, 720)
          x: (parent.width - width) / 2
          y: 44
          // Without the daemon only About has anything to show.
          source: !daemon.running && win.page !== "about" ? "StoppedPage.qml"
            : win.page === "phone" ? "PhonePage.qml"
            : win.page.charAt(0).toUpperCase() + win.page.slice(1) + "Page.qml"
        }
      }
    }
  }

  PairingPrompt {}

  // ---------- Shortcuts ----------
  Popup {
    visible: win.helpVisible
    onClosed: win.helpVisible = false
    anchors.centerIn: Overlay.overlay
    modal: true
    padding: 28
    Overlay.modal: Rectangle { color: Qt.rgba(0, 0, 0, 0.6) }
    background: Rectangle { color: theme.card; border.color: theme.line; radius: theme.radius }

    ColumnLayout {
      spacing: 10
      Mono { text: qsTr("Shortcuts"); font.bold: true; font.pixelSize: 18; Layout.bottomMargin: 6 }
      Repeater {
        model: [
          ["1 – 5", qsTr("Phones, Pair a phone, Plugins, Settings, About")],
          ["Esc", qsTr("Back to the phones")],
          ["?", qsTr("Show or hide this list")],
          ["Q", qsTr("Close the window (the daemon keeps running)")],
        ]
        RowLayout {
          required property var modelData
          spacing: 16
          Mono { text: modelData[0]; color: theme.highlight; Layout.preferredWidth: 56 }
          Mono { text: modelData[1] }
        }
      }
    }
  }
}
