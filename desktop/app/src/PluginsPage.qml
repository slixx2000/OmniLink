import QtQuick
import QtQuick.Layouts

ColumnLayout {
  spacing: 12

  readonly property int connected: daemon.phones.filter(function(p) { return p.connected }).length
  readonly property int clipboardOn: daemon.phones.filter(function(p) { return p.clipboard }).length

  Header {
    title: qsTr("Plugins")
    subtitle: qsTr("What paired phones can do with this computer")
  }

  Card {
    padding: 0
    spacing: 0

    Repeater {
      model: [
        { icon: "battery", title: qsTr("Battery"),
          blurb: qsTr("The phone's battery level and charging state, here and in the bar."),
          state: qsTr("always on"), on: false },
        { icon: "links", title: qsTr("Link sharing"),
          blurb: qsTr("Send links both ways. Links from the phone open in the default browser, unless the screen is locked."),
          state: qsTr("always on"), on: false },
        { icon: "clipboard-sync", title: qsTr("Clipboard sync"),
          blurb: qsTr("Copied text goes both ways. Password managers' copies are never sent."),
          state: clipboardOn > 0 ? qsTr("on for %1 of %2 connected").arg(clipboardOn).arg(connected)
            : qsTr("off · turn it on in the phone app"),
          on: clipboardOn > 0 },
        { icon: "notifications", title: qsTr("Phone notifications"),
          blurb: qsTr("The phone's notifications appear as desktop notifications; dismissing and their buttons work both ways."),
          state: qsTr("switched in the phone app, with excluded apps"), on: false },
      ]

      ColumnLayout {
        required property var modelData
        required property int index
        Layout.fillWidth: true
        spacing: 0

        Rectangle {
          visible: index > 0
          Layout.fillWidth: true
          implicitHeight: 1
          color: theme.line
        }

        RowLayout {
          Layout.fillWidth: true
          Layout.margins: 20
          spacing: 18

          Rectangle {
            Layout.alignment: Qt.AlignTop
            implicitWidth: 40
            implicitHeight: 40
            radius: Math.min(6, theme.radius)
            color: Qt.alpha(theme.highlight, 0.12)
            LineIcon {
              anchors.centerIn: parent
              width: 22
              height: 22
              name: modelData.icon
              color: theme.highlight
            }
          }

          ColumnLayout {
            Layout.fillWidth: true
            spacing: 4
            Mono { text: modelData.title; font.pixelSize: 15; font.bold: true }
            Body { text: modelData.blurb; font.pixelSize: 13 }
            Mono {
              Layout.topMargin: 2
              text: (modelData.on ? "● " : "○ ") + modelData.state
              color: modelData.on ? theme.accentText : theme.dim
              font.pixelSize: 12
            }
          }
        }
      }
    }
  }

  Body {
    Layout.topMargin: 8
    font.pixelSize: 13
    text: qsTr("Pairing is the permission for battery and links; unpair a phone to stop them. "
      + "Third-party plugins are planned once a sandboxed plugin model exists.")
  }
}
