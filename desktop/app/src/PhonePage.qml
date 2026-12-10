import QtQuick
import QtQuick.Controls
import QtQuick.Controls.Material
import QtQuick.Dialogs
import QtQuick.Layouts
import "Tiles.js" as Tiles

// A phone's page. The whole page takes a dropped file, sent to the phone.
Item {
  implicitHeight: page.implicitHeight

  DropArea {
    id: drop
    anchors.fill: parent
    enabled: page.connected
    onEntered: function(drag) { drag.accepted = drag.hasUrls }
    onDropped: function(dropped) {
      if (!dropped.hasUrls) return
      // ponytail: the first file only; send each if several are ever wanted.
      page.sendFile(dropped.urls[0])
      dropped.acceptProposedAction()
    }
  }

  FileDialog {
    id: chooser
    title: qsTr("Send a file to %1").arg(page.phone ? page.phone.name : "")
    onAccepted: page.sendFile(selectedFile)
  }

  ColumnLayout {
    id: page
    width: parent.width
    spacing: 12

    readonly property var phone: {
      for (var i = 0; i < daemon.phones.length; i++)
        if (daemon.phones[i].id === win.phoneId) return daemon.phones[i]
      return null
    }
    readonly property bool connected: !!phone && phone.connected
    property string linkError: ""
    property string linkSent: ""
    property bool smsSending: false
    property string smsError: ""
    property string smsSent: ""

    Connections {
      target: daemon
      function onSmsEnded(id, error) {
        if (!page.phone || id !== page.phone.id) return
        page.smsSending = false
        page.smsError = error
        if (error === "") {
          page.smsSent = qsTr("Sent from %1.").arg(page.phone.name)
          smsText.text = ""
        }
      }
    }
    property string fileError: ""
    property string ringError: ""
    property string remoteError: ""
    readonly property bool remoteInput: !!phone && phone.remoteInput
    readonly property bool controlling: !!phone && phone.controlling
    property string tasksError: ""
    readonly property bool agentTasks: !!phone && phone.agentTasks
    readonly property bool agentTask: !!phone && phone.agentTask
    property string presenceError: ""
    readonly property bool presenceLock: !!phone && phone.presenceLock
    // Local: the phone reports nothing. It stops by itself after 2 minutes.
    property bool ringing: false
    onConnectedChanged: if (!connected) ringing = false

    Timer {
      running: page.ringing
      interval: 2 * 60 * 1000
      onTriggered: page.ringing = false
    }
    readonly property var transfer: phone ? daemon.transfers[phone.id] || null : null
    readonly property bool sending: !!transfer && transfer.active

    property string tileError: ""

    // A quick action's look for this phone: its state, or why it cannot be used.
    function tileState(key) {
      var off = { detail: qsTr("not connected"), on: false, enabled: false }
      switch (key) {
      case "ring": return !connected ? off : { detail: ringing ? qsTr("ringing · stop") : "", on: ringing, enabled: true }
      case "file": return !connected ? off : { detail: sending ? qsTr("sending…") : qsTr("or drop it here"), on: false, enabled: !sending }
      case "screenshot": return !connected ? off : { detail: sending ? qsTr("sending…") : qsTr("the newest"), on: false, enabled: !sending }
      case "link": case "sms": case "photos": return !connected ? off : { detail: "", on: false, enabled: true }
      // Settings of this computer's: they work while the phone is away too.
      case "presence": return { detail: presenceLock ? qsTr("on") : qsTr("off"), on: presenceLock, enabled: !!phone }
      case "remote": return { detail: controlling ? qsTr("controlling now") : remoteInput ? qsTr("allowed") : qsTr("off"), on: remoteInput, enabled: !!phone }
      case "agent": return { detail: agentTask ? qsTr("running") : agentTasks ? qsTr("allowed") : qsTr("off"), on: agentTasks, enabled: !!phone }
      }
      return off
    }

    function tile(key) {
      tileError = ""
      switch (key) {
      case "ring":
        tileError = ringing ? daemon.stopRinging(phone.id) : daemon.ring(phone.id)
        ringing = !ringing && tileError === ""
        break
      case "file": chooser.open(); break
      case "screenshot": tileError = daemon.sendScreenshot(phone.id); break
      case "link": link.forceActiveFocus(); break
      case "sms": smsNumber.forceActiveFocus(); break
      case "photos": win.page = "photos"; break
      case "presence": tileError = daemon.setPresenceLock(phone.id, !presenceLock); break
      case "remote": tileError = daemon.setRemoteInput(phone.id, !remoteInput); break
      case "agent": tileError = daemon.setAgentTasks(phone.id, !agentTasks); break
      }
    }

    function sendFile(url) {
      fileError = daemon.sendFile(phone.id, url)
    }

    function megabytes(bytes) {
      return (bytes / 1000000).toFixed(1) + " MB"
    }

    function transferText() {
      if (!transfer) return ""
      var name = transfer.name !== "" ? transfer.name : qsTr("a file")
      if (transfer.active) {
        if (transfer.total === 0) return qsTr("%1 · waiting for the phone").arg(name)
        // Every byte is out; the receiver checks it before saying done.
        if (transfer.done >= transfer.total)
          return qsTr("%1 · %2 · checking").arg(name).arg(megabytes(transfer.total))
        return qsTr("%1 · %2 of %3").arg(name).arg(megabytes(transfer.done)).arg(megabytes(transfer.total))
      }
      if (transfer.ok)
        return transfer.name !== "" ? qsTr("Sent %1.").arg(name) : qsTr("Done: %1.").arg(megabytes(transfer.total))
      return qsTr("Failed: %1").arg(transfer.error)
    }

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
      lineIcon: "back"
      text: qsTr("Phones")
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

    RowLayout {
      Layout.fillWidth: true
      Section { Layout.fillWidth: true; label: qsTr("quick actions") }
      CommandButton {
        flat: true
        implicitHeight: 28
        text: tiles.editing ? qsTr("Done") : qsTr("Edit")
        onClicked: tiles.editing = !tiles.editing
      }
    }
    QuickTiles {
      id: tiles
      tiles: Tiles.parse(win.tiles)
      onEdited: function(list) { win.tiles = Tiles.format(list) }
      stateOf: function(key) { return page.tileState(key) }
      onActivated: function(key) { page.tile(key) }
    }
    Mono {
      visible: page.tileError !== ""
      Layout.fillWidth: true
      wrapMode: Text.Wrap
      text: page.tileError
      color: theme.error
      font.pixelSize: 13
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

    Section { label: qsTr("photos") }
    Card {
      spacing: 12
      Body {
        text: qsTr("See the phone's photos and save the ones you want here, if the phone allows this computer.")
      }
      CommandButton {
        enabled: page.connected
        lineIcon: "photos"
        text: qsTr("Browse photos")
        onClicked: win.page = "photos"
      }
    }

    Section { label: qsTr("send an SMS") }
    Card {
      spacing: 12
      Body {
        text: page.connected
          ? qsTr("The phone sends it, once you allowed this computer under Plugins, SMS in the phone app. Replies arrive as phone notifications.")
          : qsTr("The phone needs to be connected to send an SMS.")
      }
      TextField {
        id: smsNumber
        Layout.fillWidth: true
        enabled: page.connected && !page.smsSending
        placeholderText: qsTr("Number (+1 555 0100)")
        font.family: theme.mono
        inputMethodHints: Qt.ImhDialableCharactersOnly
        onTextChanged: page.smsError = ""
      }
      RowLayout {
        Layout.fillWidth: true
        spacing: 12
        TextField {
          id: smsText
          Layout.fillWidth: true
          enabled: page.connected && !page.smsSending
          placeholderText: qsTr("Message")
          maximumLength: 1600
          onAccepted: sendSms.clicked()
          onTextChanged: page.smsError = ""
        }
        CommandButton {
          id: sendSms
          Layout.preferredHeight: smsText.height
          Layout.preferredWidth: 96
          enabled: page.connected && !page.smsSending && smsNumber.text.trim() !== "" && smsText.text.trim() !== ""
          text: page.smsSending ? qsTr("Sending…") : qsTr("Send")
          onClicked: {
            if (!enabled) return
            page.smsSending = true
            page.smsError = ""
            page.smsSent = ""
            daemon.sendSms(page.phone.id, smsNumber.text, smsText.text)
          }
        }
      }
      Mono {
        visible: text !== ""
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: page.smsError !== "" ? page.smsError : page.smsSent
        color: page.smsError !== "" ? theme.error : theme.dim
        font.pixelSize: 13
      }
    }

    Section { label: qsTr("send a file") }
    Card {
      id: fileCard
      spacing: 12
      border.color: theme.accent
      border.width: drop.containsDrag ? 2 : 0
      Body {
        text: !page.connected ? qsTr("The phone needs to be connected to receive a file.")
          : drop.containsDrag ? qsTr("Drop to send it to %1.").arg(page.phone.name)
          : qsTr("Files go to the phone's Downloads folder. Choose one, or drop it anywhere on this page.")
      }
      RowLayout {
        spacing: 12
        CommandButton {
          enabled: page.connected && !page.sending
          lineIcon: "send-file"
          text: qsTr("Send a file…")
          onClicked: chooser.open()
        }
        CommandButton {
          enabled: page.connected && !page.sending
          lineIcon: "send-screenshot"
          text: qsTr("Send last screenshot")
          onClicked: page.fileError = daemon.sendScreenshot(page.phone.id)
        }
      }
      // The latest transfer with this phone, either way.
      ColumnLayout {
        visible: !!page.transfer && page.fileError === ""
        Layout.fillWidth: true
        spacing: 8
        RowLayout {
          Layout.fillWidth: true
          spacing: 12
          Mono {
            Layout.fillWidth: true
            elide: Text.ElideMiddle
            text: page.transferText()
            color: page.transfer && !page.transfer.active && !page.transfer.ok ? theme.error : theme.text
            font.pixelSize: 13
          }
          CommandButton {
            visible: page.sending
            flat: true
            implicitHeight: 28
            text: qsTr("Cancel")
            onClicked: daemon.cancelTransfer(page.phone.id)
          }
        }
        TongueMeter {
          visible: page.sending
          Layout.fillWidth: true
          implicitHeight: tongue ? 28 : 4
          tongue: win.tongueMeters
          fraction: page.transfer && page.transfer.total > 0 ? page.transfer.done / page.transfer.total : 0
          color: theme.accent
        }
      }
      Mono {
        visible: page.fileError !== ""
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: page.fileError
        color: theme.error
        font.pixelSize: 13
      }
    }

    Section { label: qsTr("find the phone") }
    Card {
      spacing: 12
      Body {
        text: page.connected
          ? qsTr("Rings at full volume, even on silent, until it is stopped on the phone or here, or for 2 minutes.")
          : qsTr("The phone needs to be connected to ring.")
      }
      RowLayout {
        spacing: 12
        CommandButton {
          enabled: page.connected
          lineIcon: "ring"
          text: qsTr("Ring phone")
          onClicked: {
            page.ringError = daemon.ring(page.phone.id)
            page.ringing = page.ringError === ""
          }
        }
        CommandButton {
          visible: page.ringing
          lineIcon: "stop-ringing"
          text: qsTr("Stop ringing")
          onClicked: {
            page.ringError = daemon.stopRinging(page.phone.id)
            page.ringing = false
          }
        }
      }
      Mono {
        visible: page.ringError !== ""
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: page.ringError
        color: theme.error
        font.pixelSize: 13
      }
    }

    Section { label: qsTr("presence lock") }
    Card {
      spacing: 8
      RowLayout {
        Layout.fillWidth: true
        spacing: 12
        Mono {
          Layout.fillWidth: true
          wrapMode: Text.Wrap
          text: qsTr("Lock this computer when the phone leaves")
        }
        Switch {
          id: presenceSwitch
          checked: page.presenceLock
          Accessible.name: qsTr("Lock this computer when the phone leaves")
          onToggled: {
            page.presenceError = daemon.setPresenceLock(page.phone.id, checked)
            // Back to the daemon's word, whether or not it took.
            checked = Qt.binding(function() { return page.presenceLock })
          }
        }
      }
      Body {
        font.pixelSize: 13
        text: qsTr("Locks about a minute after the phone goes out of reach. It never unlocks.")
      }
      Mono {
        visible: page.presenceError !== ""
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: page.presenceError
        color: theme.error
        font.pixelSize: 13
      }
    }

    Section { label: qsTr("remote input") }
    Card {
      spacing: 8
      RowLayout {
        Layout.fillWidth: true
        spacing: 12
        Mono {
          Layout.fillWidth: true
          wrapMode: Text.Wrap
          text: qsTr("Allow remote input")
        }
        Switch {
          checked: page.remoteInput
          Accessible.name: qsTr("Allow remote input")
          onToggled: {
            page.remoteError = daemon.setRemoteInput(page.phone.id, checked)
            // Back to the daemon's word, whether or not it took.
            checked = Qt.binding(function() { return page.remoteInput })
          }
        }
      }
      Body {
        font.pixelSize: 13
        text: qsTr("The phone can move the pointer and change slides while this is on.")
      }
      Mono {
        visible: page.controlling
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: qsTr("Controlling this computer now")
        color: theme.accentText
        font.pixelSize: 13
      }
      Mono {
        visible: page.remoteError !== ""
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: page.remoteError
        color: theme.error
        font.pixelSize: 13
      }
    }

    Section { label: qsTr("agent tasks") }
    Card {
      spacing: 8
      RowLayout {
        Layout.fillWidth: true
        spacing: 12
        Mono {
          Layout.fillWidth: true
          wrapMode: Text.Wrap
          text: qsTr("Allow agent tasks")
        }
        Switch {
          checked: page.agentTasks
          Accessible.name: qsTr("Allow agent tasks")
          onToggled: {
            page.tasksError = daemon.setAgentTasks(page.phone.id, checked)
            checked = Qt.binding(function() { return page.agentTasks })
          }
        }
      }
      Body {
        font.pixelSize: 13
        text: qsTr("The phone can ask to open this computer's AI agent with a prompt while this is on. Each task waits for you to choose Run in a notification here: the agent then acts without asking first, as good as running commands on this computer.")
      }
      Mono {
        visible: page.agentTask
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: qsTr("An agent task from this phone is running")
        color: theme.accentText
        font.pixelSize: 13
      }
      Mono {
        visible: page.tasksError !== ""
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: page.tasksError
        color: theme.error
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
        lineIcon: "unpair"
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
}
