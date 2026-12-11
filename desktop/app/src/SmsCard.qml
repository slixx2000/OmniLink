import QtQuick
import QtQuick.Controls.Basic as Basic
import QtQuick.Layouts

// Send an SMS through the phone (feature 5.3), as a small chat pane: who to,
// what was sent since the window opened, and a prompt to type at. Enter sends,
// Shift+Enter starts a new line.
Card {
  id: pane
  property var phone: null
  readonly property bool connected: !!phone && phone.connected
  readonly property bool active: number.activeFocus || message.activeFocus || sendButton.activeFocus
  readonly property bool ready: connected && pending === null && number.text.trim() !== "" && message.text.trim() !== ""
  property var pending: null // the message on its way: { id, to, text }
  property string error: ""

  // Kept by the window, in memory only, so it survives changing pages.
  readonly property var sent: win.smsLog.filter(function(m) { return pane.phone && m.id === pane.phone.id }).slice(-4)

  function focusNumber() { number.forceActiveFocus() }

  function send() {
    if (!ready) return
    error = ""
    pending = { id: phone.id, to: number.text.trim(), text: message.text }
    daemon.sendSms(pending.id, pending.to, pending.text)
  }

  // One SMS holds 160 plain characters or 70 of anything else; longer ones are
  // split into parts of 153 or 67.
  function parts(text) {
    var plain = /^[\x20-\x7e\n]*$/.test(text)
    var one = plain ? 160 : 70
    return text.length <= one ? 1 : Math.ceil(text.length / (plain ? 153 : 67))
  }

  spacing: 12
  border.width: active ? 2 : 1
  border.color: active ? theme.accent : theme.line

  Connections {
    target: daemon
    function onSmsEnded(id, error) {
      if (!pane.pending || id !== pane.pending.id) return
      var done = pane.pending
      pane.pending = null
      pane.error = error
      if (error !== "") return
      done.time = Qt.formatTime(new Date(), "hh:mm")
      win.smsLog = win.smsLog.concat([done])
      message.text = ""
    }
  }

  TermField {
    id: number
    Layout.fillWidth: true
    prompt: qsTr("to ❯")
    placeholderText: qsTr("+260 97 000 0000")
    enabled: pane.connected && pane.pending === null
    inputMethodHints: Qt.ImhDialableCharactersOnly
    onTextChanged: pane.error = ""
    onAccepted: message.forceActiveFocus()
    KeyNavigation.tab: message
  }

  // The conversation: what this computer sent, newest at the bottom.
  ColumnLayout {
    Layout.fillWidth: true
    Layout.topMargin: 4
    Layout.bottomMargin: 4
    spacing: 8

    // Keeps the column as wide as the card, so bubbles sit at its right edge.
    Item { Layout.fillWidth: true; implicitHeight: 0 }

    Mono {
      visible: pane.sent.length === 0 && pane.pending === null
      Layout.fillWidth: true
      horizontalAlignment: Text.AlignHCenter
      Layout.topMargin: 12
      Layout.bottomMargin: 12
      text: pane.connected ? qsTr("~ nothing sent yet. say hi ~") : qsTr("~ phone is away ~")
      color: theme.dim
      font.pixelSize: 13
    }

    Repeater {
      model: pane.pending ? pane.sent.concat([pane.pending]) : pane.sent
      delegate: ColumnLayout {
        id: bubble
        required property var modelData
        readonly property bool sending: modelData.time === undefined
        Layout.alignment: Qt.AlignRight
        spacing: 3
        opacity: sending ? 0.6 : 1

        Rectangle {
          Layout.alignment: Qt.AlignRight
          implicitWidth: Math.min(body.implicitWidth + 28, pane.width * 0.72)
          implicitHeight: body.height + 18
          color: Qt.alpha(theme.accent, 0.16)
          border.width: 1
          border.color: Qt.alpha(theme.accent, 0.55)
          radius: theme.radius

          Text {
            id: body
            x: 14
            y: 9
            width: parent.width - 28
            text: bubble.modelData.text
            textFormat: Text.PlainText
            wrapMode: Text.Wrap
            color: theme.text
            font.pixelSize: 14
          }
        }
        Mono {
          Layout.alignment: Qt.AlignRight
          text: bubble.sending ? qsTr("%1 · sending…").arg(bubble.modelData.to)
            : qsTr("%1 · %2 ✓").arg(bubble.modelData.to).arg(bubble.modelData.time)
          color: theme.dim
          font.pixelSize: 11
        }

        NumberAnimation on scale { from: 0.92; to: 1; duration: 160; easing.type: Easing.OutBack }
      }
    }
  }

  RowLayout {
    Layout.fillWidth: true
    spacing: 12

    Basic.TextArea {
      id: message
      Layout.fillWidth: true
      enabled: pane.connected && pane.pending === null
      placeholderText: qsTr("message…")
      wrapMode: TextEdit.Wrap
      leftPadding: 32
      rightPadding: 12
      topPadding: 11
      bottomPadding: 11
      color: enabled ? theme.text : theme.dim
      placeholderTextColor: theme.dim
      selectionColor: theme.accent
      selectedTextColor: theme.accentForeground
      font.family: theme.mono
      font.pixelSize: 14
      KeyNavigation.priority: KeyNavigation.BeforeItem
      KeyNavigation.tab: sendButton
      KeyNavigation.backtab: number
      onTextChanged: {
        pane.error = ""
        if (length > 1600) remove(1600, length)
      }
      Keys.onPressed: function(event) {
        if ((event.key === Qt.Key_Return || event.key === Qt.Key_Enter) && !(event.modifiers & Qt.ShiftModifier)) {
          pane.send()
          event.accepted = true
        }
      }

      background: Rectangle {
        color: theme.background
        radius: Math.min(6, theme.radius)
        border.width: message.activeFocus ? 2 : 1
        border.color: message.activeFocus ? theme.accent : theme.line
        Mono {
          x: 12
          y: 11
          text: "❯"
          color: message.activeFocus ? theme.accentText : theme.dim
        }
      }
    }

    CommandButton {
      id: sendButton
      Layout.alignment: Qt.AlignBottom
      Layout.preferredWidth: 96
      Layout.preferredHeight: 40
      enabled: pane.ready
      text: pane.pending ? qsTr("…") : qsTr("Send ↵")
      onClicked: pane.send()
    }
  }

  RowLayout {
    Layout.fillWidth: true
    spacing: 12
    Mono {
      Layout.fillWidth: true
      wrapMode: Text.Wrap
      text: pane.error !== "" ? pane.error
        : !pane.connected ? qsTr("Connect the phone to send.")
        : pane.sent.length === 0 ? qsTr("enter sends · first allow it on the phone: Plugins → SMS")
        : qsTr("enter sends · shift+enter new line")
      color: pane.error !== "" ? theme.error : theme.dim
      font.pixelSize: 12
    }
    Mono {
      visible: message.length > 0
      text: qsTr("%1 chars · %2 SMS").arg(message.length).arg(pane.parts(message.text))
      color: theme.dim
      font.pixelSize: 12
    }
  }
}
