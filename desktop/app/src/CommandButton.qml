import QtQuick
import QtQuick.Controls

// The app's button: `primary` (filled with the accent, one per screen),
// quiet (outlined), `danger` (outlined, in the error colour) or `flat` (a
// border only on hover and focus).
AbstractButton {
  id: button
  property bool primary: false
  property bool danger: false
  property bool flat: false

  implicitHeight: 38
  implicitWidth: label.implicitWidth + 36
  hoverEnabled: true
  focusPolicy: Qt.StrongFocus
  Keys.onReturnPressed: clicked()
  Keys.onEnterPressed: clicked()

  contentItem: Mono {
    id: label
    text: button.text
    font.bold: button.primary
    horizontalAlignment: Text.AlignHCenter
    verticalAlignment: Text.AlignVCenter
    color: !button.enabled ? theme.dim
      : button.primary ? theme.accentForeground
      : button.danger ? theme.error : theme.text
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
