import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
  spacing: 12

  Header {
    title: qsTr("Settings")
    subtitle: qsTr("This computer and the OmniLink daemon")
  }

  Section { label: qsTr("this computer") }
  Card {
    spacing: 12
    Field { label: qsTr("name"); value: daemon.name || "—" }
    RowLayout {
      Layout.fillWidth: true
      spacing: 12
      Mono { text: qsTr("id"); color: theme.dim; Layout.preferredWidth: 140; Layout.alignment: Qt.AlignTop }
      TextEdit {
        Layout.fillWidth: true
        readOnly: true
        selectByMouse: true
        textFormat: TextEdit.PlainText
        text: daemon.id ? win.fingerprint(daemon.id) : "—"
        color: theme.text
        selectionColor: theme.line
        selectedTextColor: theme.text
        font.family: theme.mono
        font.pixelSize: 14
      }
    }
    Body {
      font.pixelSize: 13
      text: qsTr("Phones know this computer by this name and id. The id is the fingerprint of its certificate; "
        + "the phone shows the same one.")
    }
  }

  Section { label: qsTr("daemon") }
  Card {
    spacing: 12
    Field { label: qsTr("state"); value: daemon.running ? "● " + qsTr("running") : qsTr("stopped") }
    Field { label: qsTr("service"); value: "omnilink.service" }
    Body {
      text: qsTr("The daemon runs as a systemd user service with your graphical session and keeps phones "
        + "connected whether this window is open or not. This window only talks to it over D-Bus.")
    }
    Mono { text: "systemctl --user restart omnilink"; color: theme.dim; font.pixelSize: 13 }
    Mono { text: "journalctl --user -u omnilink"; color: theme.dim; font.pixelSize: 13 }
  }

  Section { label: qsTr("appearance") }
  Card {
    spacing: 12
    RowLayout {
      Layout.fillWidth: true
      spacing: 12
      Mono {
        Layout.fillWidth: true
        wrapMode: Text.Wrap
        text: qsTr("Draw meters as the chameleon's tongue")
      }
      Switch {
        checked: win.tongueMeters
        Accessible.name: qsTr("Draw meters as the chameleon's tongue")
        onToggled: win.tongueMeters = checked
      }
    }
    Body {
      text: theme.omarchy ? qsTr("Colours and corners follow the current Omarchy theme.")
        : qsTr("OmniLink's own colours. On Omarchy they follow the current theme.")
    }
  }
}
