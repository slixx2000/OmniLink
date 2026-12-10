import QtQuick
import QtQuick.Controls.Basic as Basic

// A one-line input as a terminal prompt: "❯ type here", the border taking the
// theme's accent with the keyboard, like a focused window.
Basic.TextField {
  id: field
  property string prompt: "❯"

  implicitHeight: 40
  leftPadding: glyph.width + 22
  rightPadding: 12
  verticalAlignment: TextInput.AlignVCenter
  color: enabled ? theme.text : theme.dim
  placeholderTextColor: theme.dim
  selectionColor: theme.accent
  selectedTextColor: theme.accentForeground
  font.family: theme.mono
  font.pixelSize: 14

  background: Rectangle {
    color: theme.background
    radius: Math.min(6, theme.radius)
    border.width: field.activeFocus ? 2 : 1
    border.color: field.activeFocus ? theme.accent : theme.line
    Behavior on border.color { ColorAnimation { duration: 120 } }

    Mono {
      id: glyph
      x: 12
      anchors.verticalCenter: parent.verticalCenter
      text: field.prompt
      color: field.activeFocus ? theme.accentText : theme.dim
    }
  }
}
