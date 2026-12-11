import QtQuick
import QtQuick.Layouts

// A page's title and one line of state under it; trailing items go right.
RowLayout {
  default property alias trailing: actions.data
  property string title
  property string subtitle

  Layout.fillWidth: true
  Layout.bottomMargin: 8
  spacing: 16

  ColumnLayout {
    Layout.fillWidth: true
    spacing: 4
    RowLayout {
      Layout.fillWidth: true
      spacing: 10
      Mono {
        text: "❯"
        color: theme.accentText
        font.pixelSize: 24
        font.bold: true
      }
      Mono {
        text: title
        font.pixelSize: 24
        font.bold: true
        elide: Text.ElideRight
        Layout.fillWidth: true
      }
    }
    Mono {
      visible: text !== ""
      text: subtitle
      color: theme.dim
    }
  }
  RowLayout {
    id: actions
    spacing: 8
  }
}
