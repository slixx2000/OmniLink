import QtQuick
import QtQuick.Layouts

ColumnLayout {
  spacing: 10

  Mark {
    Layout.alignment: Qt.AlignHCenter
    Layout.topMargin: 24
    Layout.bottomMargin: 8
    implicitWidth: 120
    implicitHeight: 90
    color: theme.highlight
  }
  Mono {
    Layout.alignment: Qt.AlignHCenter
    text: "OmniLink"
    font.pixelSize: 26
    font.bold: true
  }
  Mono {
    Layout.alignment: Qt.AlignHCenter
    text: "One Connection. Infinite Possibilities."
    color: theme.dim
  }
  Mono {
    Layout.alignment: Qt.AlignHCenter
    Layout.bottomMargin: 20
    text: "v" + Qt.application.version
    color: theme.dim
    font.pixelSize: 12
  }

  Card {
    spacing: 8
    Body {
      color: theme.text
      text: qsTr("Local-first: no account, no cloud. Phone and computer talk directly over your network, "
        + "over TLS, after you pair them by comparing a code.")
    }
    Body { text: qsTr("Open source under the MIT License.") }
  }

  Section { label: qsTr("authors") }
  Card {
    spacing: 14
    Repeater {
      // The same list as the phone app's About screen.
      model: [
        { name: "slixx2000", role: qsTr("Maintainer and developer") },
        { name: "EMMD474", role: qsTr("Developer") },
        { name: "nullcandyy", role: qsTr("UI/UX design") }
      ]
      delegate: ColumnLayout {
        required property var modelData
        spacing: 2
        Mono { text: modelData.name; font.bold: true }
        Mono { text: modelData.role; color: theme.dim; font.pixelSize: 13 }
      }
    }
  }

  Section { label: qsTr("credits") }
  Body {
    font.pixelSize: 13
    text: qsTr("Built with Qt %1, used under the GNU LGPL v3. Text is set in your system's monospace and sans fonts.")
      .arg(daemon.qtVersion)
  }
}
