import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// A phone asks to pair: the code, full attention. The desktop notification
// asks too; whichever is answered first counts (the daemon decides), and the
// daemon's PairingEnded closes this.
Popup {
  id: prompt
  readonly property var request: daemon.request
  readonly property bool asking: request.requestId !== undefined

  visible: asking
  parent: Overlay.overlay
  anchors.centerIn: parent
  width: 460
  modal: true
  closePolicy: Popup.NoAutoClose
  padding: 32
  onOpened: reject.forceActiveFocus()

  Overlay.modal: Rectangle { color: Qt.alpha(theme.background, 0.85) }
  background: Rectangle { color: theme.card; border.color: theme.line; radius: theme.radius }

  ColumnLayout {
    anchors.fill: parent
    spacing: 14

    Mono { text: "# " + qsTr("pairing request"); color: theme.dim; font.pixelSize: 12 }
    Mono {
      Layout.fillWidth: true
      text: qsTr("Pair with %1?").arg(prompt.request.name || "")
      font.pixelSize: 20
      font.bold: true
      elide: Text.ElideRight
    }
    Body { text: qsTr("Check that the phone shows the same code.") }

    Mono {
      Layout.alignment: Qt.AlignHCenter
      Layout.topMargin: 10
      Layout.bottomMargin: 10
      text: String(prompt.request.code || "").replace(/^(\d{3})(\d{3})$/, "$1 $2")
      font.pixelSize: 54
      font.bold: true
      font.letterSpacing: 4
    }

    RowLayout {
      visible: !prompt.request.answered
      Layout.alignment: Qt.AlignRight
      spacing: 10
      CommandButton {
        id: reject
        text: qsTr("Reject")
        onClicked: daemon.answerPairing(false)
      }
      CommandButton {
        primary: true
        text: qsTr("Codes match")
        onClicked: daemon.answerPairing(true)
      }
    }
    Mono {
      visible: !!prompt.request.answered
      Layout.alignment: Qt.AlignHCenter
      text: qsTr("Waiting for %1…").arg(prompt.request.name || "")
      color: theme.dim
    }
  }
}
