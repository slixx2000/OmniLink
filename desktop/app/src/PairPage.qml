import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
  id: page
  spacing: 12

  property double now: Date.now()
  readonly property int remaining: daemon.pairingDeadline > 0
    ? Math.max(0, Math.ceil((daemon.pairingDeadline - now) / 1000)) : -1

  function clock(seconds) {
    return Math.floor(seconds / 60) + ":" + String(seconds % 60).padStart(2, "0")
  }

  Timer {
    running: daemon.pairing
    interval: 250
    repeat: true
    triggeredOnStart: true
    onTriggered: page.now = Date.now()
  }

  Header {
    title: qsTr("Pair a phone")
    subtitle: qsTr("Let one new phone pair with this computer")
  }

  // State first: is pairing mode on, and for how long.
  Card {
    padding: 24
    spacing: 14

    RowLayout {
      Layout.fillWidth: true
      spacing: 20
      // Looking out for phones while pairing is on.
      Chameleon {
        mood: daemon.pairing ? "searching" : "idle"
        color: daemon.pairing ? theme.accentText : theme.dim
        pixelSize: 11
      }
      ColumnLayout {
        Layout.fillWidth: true
        spacing: 6
        Mono {
          text: daemon.pairing ? "● " + qsTr("Waiting for a phone") : qsTr("Pairing mode is off")
          color: daemon.pairing ? theme.accentText : theme.text
          font.pixelSize: 17
          font.bold: true
        }
        Body {
          text: daemon.pairing
            ? qsTr("Phones on this network can ask to pair until one pairs or the time runs out.")
            : qsTr("Phones can only ask to pair while it is on: for 2 minutes, or until one phone pairs.")
        }
      }
      Mono {
        visible: daemon.pairing && page.remaining >= 0
        text: page.clock(page.remaining)
        font.pixelSize: 34
        font.bold: true
      }
    }

    // The window draining away.
    Rectangle {
      visible: daemon.pairing && page.remaining >= 0
      Layout.fillWidth: true
      implicitHeight: 3
      color: theme.line
      Rectangle {
        height: parent.height
        width: parent.width * Math.min(1, page.remaining / 120)
        color: theme.accent
        Behavior on width { NumberAnimation { duration: 250 } }
      }
    }

    RowLayout {
      Layout.topMargin: 4
      spacing: 16
      CommandButton {
        primary: !daemon.pairing
        text: daemon.pairing ? qsTr("Stop") : qsTr("Start pairing")
        onClicked: daemon.setPairing(!daemon.pairing)
      }
      Mono {
        visible: daemon.result !== ""
        text: daemon.result
        color: daemon.resultPaired ? theme.accentText : theme.dim
        font.pixelSize: 13
      }
    }
  }

  // Read once per pairing window: addresses rarely change in two minutes.
  readonly property string qr: daemon.pairing ? daemon.pairingQr() : ""

  Section { label: qsTr("on the phone") }
  Card {
    spacing: 10
    RowLayout {
      visible: page.qr !== ""
      Layout.fillWidth: true
      Layout.bottomMargin: 6
      spacing: 20
      Image {
        source: page.qr
        smooth: false
        Layout.preferredWidth: 180
        Layout.preferredHeight: 180
        fillMode: Image.PreserveAspectFit
      }
      Body {
        Layout.fillWidth: true
        text: qsTr("Open OmniLink, tap Scan QR code under Pair a computer and point the camera here. "
          + "It works where Nearby does not.")
        color: theme.text
      }
    }
    Repeater {
      model: [
        page.qr !== ""
          ? qsTr("Or tap Pair next to “%1” under Nearby.").arg(daemon.name || qsTr("this computer"))
          : qsTr("Open OmniLink and tap Pair next to “%1” under Nearby.").arg(daemon.name || qsTr("this computer")),
        qsTr("Both screens show a 6-digit code. If they match, choose Codes match on each."),
      ]
      RowLayout {
        required property string modelData
        required property int index
        Layout.fillWidth: true
        spacing: 12
        Mono { text: (index + 1) + "."; color: theme.dim; Layout.alignment: Qt.AlignTop }
        Body { text: modelData; color: theme.text }
      }
    }
    Body {
      font.pixelSize: 13
      text: qsTr("The code also appears as a desktop notification; answering either one is enough.")
    }
  }

  Section { label: qsTr("connect by address") }
  Card {
    spacing: 10
    Body {
      text: qsTr("If this computer is not listed (some networks block discovery), enter one of these "
        + "addresses under Connect by address in the phone app.")
    }
    Repeater {
      model: daemon.addresses
      Mono {
        required property string modelData
        text: modelData
        Layout.leftMargin: 4
      }
    }
    Mono {
      visible: daemon.addresses.length === 0
      text: qsTr("No network address: is this computer online?")
      color: theme.error
    }
    Field {
      Layout.topMargin: 4
      label: qsTr("port")
      value: String(daemon.port)
    }
  }
}
