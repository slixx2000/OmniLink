import QtQuick
import QtQuick.Layouts

// The daemon's name is not on the session bus. The window recovers by itself
// when it appears.
ColumnLayout {
  spacing: 14

  // Asleep, like the daemon.
  Chameleon {
    Layout.topMargin: 64
    Layout.alignment: Qt.AlignHCenter
    mood: "asleep"
    color: theme.dim
    pixelSize: 16
  }
  Mono {
    Layout.alignment: Qt.AlignHCenter
    Layout.topMargin: 8
    text: qsTr("The OmniLink daemon is not running")
    font.pixelSize: 20
    font.bold: true
  }
  Body {
    Layout.maximumWidth: 460
    Layout.alignment: Qt.AlignHCenter
    horizontalAlignment: Text.AlignHCenter
    text: qsTr("It keeps your phones connected in the background; this window only shows what it is doing. "
      + "Start it as a systemd user service:")
  }
  Rectangle {
    Layout.alignment: Qt.AlignHCenter
    Layout.topMargin: 4
    implicitWidth: command.implicitWidth + 40
    implicitHeight: command.implicitHeight + 24
    color: theme.card
    border.color: theme.line
    radius: Math.min(6, theme.radius)
    TextEdit {
      id: command
      anchors.centerIn: parent
      readOnly: true
      selectByMouse: true
      text: "systemctl --user start omnilink"
      color: theme.text
      selectionColor: theme.line
      selectedTextColor: theme.text
      font.family: theme.mono
      font.pixelSize: 15
    }
  }
  Body {
    Layout.alignment: Qt.AlignHCenter
    horizontalAlignment: Text.AlignHCenter
    font.pixelSize: 13
    text: qsTr("This window picks it up as soon as it starts.")
  }
}
