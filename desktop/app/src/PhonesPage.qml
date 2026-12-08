import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
  spacing: 12

  readonly property int connectedCount: daemon.phones.filter(function(p) { return p.connected }).length

  Header {
    title: qsTr("Phones")
    subtitle: daemon.phones.length === 0 ? qsTr("None paired yet")
      : qsTr("%1 paired · %2 connected").arg(daemon.phones.length).arg(connectedCount)
    CommandButton {
      visible: daemon.phones.length > 0
      lineIcon: "pair"
      text: qsTr("Pair a phone")
      onClicked: win.go("pair")
    }
  }

  Repeater {
    model: daemon.phones
    delegate: PhoneCard {}
  }

  Card {
    visible: daemon.phones.length === 0
    padding: 28
    spacing: 12
    Mono { text: qsTr("No phone paired yet"); font.pixelSize: 16; font.bold: true }
    Body {
      text: qsTr("Pair a phone to see its battery here and in the bar, send links both ways, "
        + "sync the clipboard and get its notifications on this computer.")
    }
    CommandButton {
      Layout.topMargin: 6
      primary: true
      text: qsTr("Pair a phone")
      onClicked: win.go("pair")
    }
  }

  Body {
    Layout.topMargin: 12
    font.pixelSize: 13
    text: qsTr("Phones stay connected through the OmniLink daemon whether this window is open or not.")
  }

  component PhoneCard: AbstractButton {
    id: card
    required property var modelData
    Layout.fillWidth: true
    implicitHeight: 104
    hoverEnabled: true
    onClicked: win.open(modelData.id)

    background: Rectangle {
      color: theme.card
      radius: theme.radius
      border.width: card.visualFocus || cardDrop.containsDrag ? 2 : 1
      border.color: cardDrop.containsDrag ? theme.accent
        : card.hovered || card.visualFocus ? theme.dim : theme.line
    }

    // A file dropped on a connected phone is sent to it; its page shows how
    // that goes.
    DropArea {
      id: cardDrop
      anchors.fill: parent
      enabled: card.modelData.connected
      onEntered: function(drag) { drag.accepted = drag.hasUrls }
      onDropped: function(dropped) {
        if (!dropped.hasUrls) return
        daemon.sendFile(card.modelData.id, dropped.urls[0])
        dropped.acceptProposedAction()
        win.open(card.modelData.id)
      }
    }

    contentItem: RowLayout {
      spacing: 20

      Mark {
        Layout.leftMargin: 24
        implicitWidth: 44
        implicitHeight: 33
        color: theme.text
        opacity: card.modelData.connected ? 1 : 0.35
      }

      ColumnLayout {
        Layout.fillWidth: true
        spacing: 6
        Mono {
          Layout.fillWidth: true
          text: card.modelData.name
          font.pixelSize: 17
          font.bold: true
          elide: Text.ElideRight
        }
        Row {
          spacing: 0
          Mono {
            text: card.modelData.connected ? "● " + qsTr("connected") : "○ " + qsTr("not connected")
            color: card.modelData.connected ? theme.text : theme.dim
            font.pixelSize: 13
          }
          Mono {
            visible: card.modelData.connected
            text: "  ·  "
            color: theme.dim
            font.pixelSize: 13
          }
          Mono {
            visible: card.modelData.connected
            text: card.modelData.clipboard ? qsTr("clipboard sync on") : qsTr("clipboard sync off")
            color: card.modelData.clipboard ? theme.accent : theme.dim
            font.pixelSize: 13
          }
        }
      }

      ColumnLayout {
        visible: card.modelData.known
        spacing: 2
        Mono {
          Layout.alignment: Qt.AlignRight
          text: card.modelData.percent + "%"
          font.pixelSize: 26
          font.bold: true
        }
        // A small gauge under the number.
        Rectangle {
          Layout.alignment: Qt.AlignRight
          Layout.topMargin: 2
          implicitWidth: 56
          implicitHeight: 3
          color: theme.line
          Rectangle {
            width: parent.width * card.modelData.percent / 100
            height: parent.height
            color: card.modelData.percent <= 15 && !card.modelData.charging ? theme.error : theme.text
          }
        }
        Mono {
          Layout.alignment: Qt.AlignRight
          text: card.modelData.charging ? qsTr("charging") : qsTr("on battery")
          color: theme.dim
          font.pixelSize: 12
        }
      }

      Mono {
        Layout.rightMargin: 20
        text: "›"
        color: theme.dim
        font.pixelSize: 22
      }
    }

    HoverHandler { cursorShape: Qt.PointingHandCursor }
  }
}
