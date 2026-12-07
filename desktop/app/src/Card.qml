import QtQuick
import QtQuick.Layouts

Rectangle {
  default property alias content: column.data
  property alias spacing: column.spacing
  property int padding: 20

  Layout.fillWidth: true
  implicitHeight: column.implicitHeight + padding * 2
  color: theme.card
  border.color: theme.line
  border.width: 1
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
