import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Material
import QtQuick.Layouts

ColumnLayout {
  id: page
  spacing: 12

  readonly property var phone: {
    for (var i = 0; i < daemon.phones.length; i++)
      if (daemon.phones[i].id === win.phoneId) return daemon.phones[i]
    return null
  }
  readonly property bool connected: !!phone && phone.connected
  property string linkError: ""
  property string linkSent: ""

  // Unpaired (here or elsewhere): back to the list.
  // Later, as this page is destroyed by it.
  onPhoneChanged: if (!phone) Qt.callLater(win.go, "phones")

  function send() {
    linkSent = ""
    linkError = daemon.sendLink(phone.id, link.text)
    if (linkError === "") {
      linkSent = qsTr("Sent to %1. It shows as a notification on the phone.").arg(phone.name)
      link.text = ""
    }
  }

  CommandButton {
    flat: true
    Layout.leftMargin: -18
    text: "‹ " + qsTr("Phones")
    onClicked: win.go("phones")
    Layout.bottomMargin: 4
  }

  Header {
    title: page.phone ? page.phone.name : ""
    subtitle: page.connected ? "● " + qsTr("connected") : "○ " + qsTr("not connected")
  }

  Card {
    spacing: 12
    Field {
      label: qsTr("battery")
      value: !page.connected ? "—" : !page.phone.known ? qsTr("not reported yet")
        : page.phone.percent + "%" + (page.phone.charging ? " · " + qsTr("charging") : "")
    }
    Field {
      label: qsTr("clipboard sync")
      value: !page.connected ? "—" : page.phone.clipboard ? qsTr("on") : qsTr("off · switched in the phone app")
      on: page.connected && page.phone.clipboard
    }
  }

  Section { label: qsTr("send a link") }
  Card {
    spacing: 12
    Body {
      text: page.connected
        ? qsTr("The phone offers to open it: it arrives as a notification that opens the link when tapped.")
        : qsTr("The phone needs to be connected to receive a link.")
    }
    RowLayout {
      Layout.fillWidth: true
      spacing: 12
      TextField {
        id: link
        Layout.fillWidth: true
        enabled: page.connected
        placeholderText: qsTr("Link (https://…)")
        font.family: theme.mono
        inputMethodHints: Qt.ImhUrlCharactersOnly | Qt.ImhNoAutoUppercase
        onAccepted: if (text.trim() !== "") page.send()
        onTextChanged: page.linkError = ""
      }
      CommandButton {
        Layout.preferredHeight: link.height
        Layout.preferredWidth: 96
        primary: true
        enabled: page.connected && link.text.trim() !== ""
        text: qsTr("Send")
        onClicked: page.send()
      }
    }
    Mono {
      visible: text !== ""
      Layout.fillWidth: true
      wrapMode: Text.Wrap
      text: page.linkError !== "" ? page.linkError : page.linkSent
      color: page.linkError !== "" ? theme.error : theme.dim
      font.pixelSize: 13
    }
  }

  Section { label: qsTr("identity") }
  Card {
    spacing: 12
    TextEdit {
      readOnly: true
      selectByMouse: true
      textFormat: TextEdit.PlainText
      text: win.fingerprint(page.phone ? page.phone.id : "")
      color: theme.text
      selectionColor: theme.line
      selectedTextColor: theme.text
      font.family: theme.mono
      font.pixelSize: 14
      font.letterSpacing: 0.5
    }
    Body {
      font.pixelSize: 13
      text: qsTr("The phone's id: the fingerprint of its certificate. This computer trusts the phone by it.")
    }
  }

  RowLayout {
    Layout.topMargin: 16
    Layout.fillWidth: true
    spacing: 16
    Body {
      font.pixelSize: 13
      text: qsTr("Unpairing disconnects the phone at once; it has to pair again to reconnect.")
    }
    CommandButton {
      danger: true
      text: qsTr("Unpair…")
      onClicked: confirm.open()
    }
  }

  Dialog {
    id: confirm
    parent: Overlay.overlay
    anchors.centerIn: parent
    modal: true
    width: 420
    Overlay.modal: Rectangle { color: Qt.rgba(0, 0, 0, 0.6) }
    padding: 24
    property string error: ""
    // Focus starts on Cancel, so a stray Enter or Space does no harm.
    onOpened: { error = ""; cancel.forceActiveFocus() }
    background: Rectangle { color: theme.card; border.color: theme.line; radius: theme.radius }

    ColumnLayout {
      anchors.fill: parent
      spacing: 14
      Mono {
        text: qsTr("Unpair %1?").arg(page.phone ? page.phone.name : "")
        font.pixelSize: 18
        font.bold: true
      }
      Body { text: qsTr("It is told at once and disconnected. To use it with this computer again, pair it again.") }
      Mono {
        visible: confirm.error !== ""
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: confirm.error
        color: theme.error
      }
      RowLayout {
        Layout.topMargin: 6
        Layout.alignment: Qt.AlignRight
        spacing: 10
        CommandButton { id: cancel; text: qsTr("Cancel"); onClicked: confirm.close() }
        CommandButton {
          danger: true
          text: qsTr("Unpair")
          onClicked: {
            confirm.error = daemon.unpair(page.phone.id)
            if (confirm.error === "") confirm.close()
          }
        }
      }
    }
  }
}
