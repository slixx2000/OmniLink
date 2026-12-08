import QtQuick
import QtQuick.Controls

// The app's button: `primary` (filled with the accent, one per screen),
// quiet (outlined), `danger` (outlined, in the error colour) or `flat` (a
// border only on hover and focus). `lineIcon` names an icon from Icons.js to
// show before the text.
AbstractButton {
  id: button
  property bool primary: false
  property bool danger: false
  property bool flat: false
  property string lineIcon: ""
  readonly property color foreground: !enabled ? theme.dim
    : primary ? theme.accentForeground
    : danger ? theme.error : theme.text

  implicitHeight: 38
  implicitWidth: content.implicitWidth + 36
  hoverEnabled: true
  focusPolicy: Qt.StrongFocus
  Keys.onReturnPressed: clicked()
  Keys.onEnterPressed: clicked()

  contentItem: Item {
    Row {
      id: content
      anchors.centerIn: parent
      spacing: 10
      LineIcon {
        visible: button.lineIcon !== ""
        anchors.verticalCenter: parent.verticalCenter
        width: 18
        height: 18
        name: button.lineIcon
        color: button.foreground
      }
      Mono {
        anchors.verticalCenter: parent.verticalCenter
        text: button.text
        font.bold: button.primary
        color: button.foreground
      }
    }
  }

  background: Rectangle {
    radius: Math.min(6, theme.radius)
    color: button.primary ? (button.enabled ? theme.accent : theme.line)
      : button.hovered || button.down ? theme.line : "transparent"
    opacity: button.primary && button.down ? 0.8 : 1
    border.width: button.visualFocus ? 2 : button.primary || button.flat ? 0 : 1
    border.color: button.visualFocus ? theme.text : button.danger ? theme.error : theme.line
  }

  HoverHandler { cursorShape: Qt.PointingHandCursor }
}
