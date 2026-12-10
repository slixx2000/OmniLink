import QtQuick
import QtQuick.Layouts

Rectangle {
  default property alias content: column.data
  property alias spacing: column.spacing
  property int padding: 20

  Layout.fillWidth: true
  implicitHeight: column.implicitHeight + padding * 2
  color: theme.card
  // No border: the surface sets a card apart (theme.card), and an outline is left to mean a button.
  border.color: theme.line
  border.width: 0
  radius: theme.radius

  ColumnLayout {
    id: column
    anchors.left: parent.left
    anchors.right: parent.right
    anchors.top: parent.top
    anchors.margins: parent.padding
    spacing: 10
  }
}
