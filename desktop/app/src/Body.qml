import QtQuick
import QtQuick.Layouts

// Explanations: the system sans, dimmed, wrapping to the column.
Text {
  Layout.fillWidth: true
  textFormat: Text.PlainText
  wrapMode: Text.WordWrap
  color: theme.dim
  font.pixelSize: 14
  lineHeight: 1.25
}
