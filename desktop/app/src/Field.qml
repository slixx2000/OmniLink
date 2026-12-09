import QtQuick
import QtQuick.Layouts

// "label      value", the value optionally in the accent (something on).
RowLayout {
  property string label
  property string value
  property bool on: false

  Layout.fillWidth: true
  spacing: 12

  Mono {
    text: parent.label
    color: theme.dim
    Layout.preferredWidth: 140
  }
  Mono {
    text: parent.value
    color: parent.on ? theme.accentText : theme.text
    elide: Text.ElideRight
    Layout.fillWidth: true
  }
}
