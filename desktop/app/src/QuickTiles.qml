import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import "Tiles.js" as Tiles

// The phone page's quick actions: the user's tiles in four columns, wide or
// compact, as on the phone. In edit mode: drag a tile onto another to move it,
// click one for its buttons (move, resize, remove), click an unused one to add it.
ColumnLayout {
  id: root
  property var tiles: []
  property bool editing: false
  // key -> { detail, on, enabled }, for this phone.
  property var stateOf: function(key) { return { detail: "", on: false, enabled: true } }
  signal activated(string key)
  signal edited(var tiles)

  property string selected: ""
  onEditingChanged: selected = ""
  readonly property int gap: 10
  readonly property real column: Math.floor((width - gap * 3) / 4)
  Layout.fillWidth: true
  spacing: 12

  component Tile: Rectangle {
    id: tile
    property string key: ""
    property bool wide: true
    property bool adding: false
    readonly property var action: Tiles.action(key) || { icon: "", title: "" }
    readonly property var state: adding ? { detail: qsTr("add"), on: false, enabled: true } : root.stateOf(key)
    readonly property bool on: !root.editing && state.on
    readonly property bool usable: root.editing || state.enabled
    readonly property color ink: on ? theme.accentForeground : theme.text

    width: wide ? root.column * 2 + root.gap : root.column
    height: 88 // one height, so a row of tiles lines up
    radius: theme.radius
    color: on ? theme.accent : adding ? "transparent" : theme.card
    // An outline only where it means something: selected, focused, or a tile to add.
    border.width: root.selected === key && root.editing ? 2 : activeFocus || adding ? 1 : 0
    border.color: root.selected === key && root.editing ? theme.accent : theme.line
    opacity: usable ? 1 : 0.45
    activeFocusOnTab: true
    Accessible.role: action.toggle && !root.editing ? Accessible.CheckBox : Accessible.Button
    Accessible.name: action.title
    Accessible.description: state.detail
    Accessible.checkable: !!action.toggle
    Accessible.checked: on
    Accessible.onPressAction: click()
    Keys.onSpacePressed: click()
    Keys.onReturnPressed: click()
    signal click

    ColumnLayout {
      id: content
      anchors.fill: parent
      anchors.margins: 12
      spacing: 4
      // Wide: icon at the top, name and state at the bottom. Compact: the icon in the middle.
      Item { Layout.fillHeight: true; visible: !tile.wide }
      LineIcon {
        name: tile.action.icon
        color: tile.ink
        implicitWidth: 22
        implicitHeight: 22
        Layout.alignment: tile.wide ? Qt.AlignLeft : Qt.AlignHCenter
      }
      Item { Layout.fillHeight: true }
      Mono {
        visible: tile.wide
        Layout.fillWidth: true
        text: tile.action.title
        color: tile.ink
        font.bold: true
        font.pixelSize: 14
        elide: Text.ElideRight
      }
      Mono {
        visible: tile.wide // kept when empty, so names line up across a row
        Layout.fillWidth: true
        text: tile.state.detail || " "
        color: tile.on ? theme.accentForeground : theme.dim
        font.pixelSize: 12
        elide: Text.ElideRight
      }
    }
  }

  Flow {
    Layout.fillWidth: true
    spacing: root.gap
    visible: root.tiles.length > 0

    Repeater {
      model: root.tiles
      delegate: Item {
        id: slot
        required property var modelData
        required property int index
        width: face.width
        height: face.height

        Tile {
          id: face
          key: slot.modelData.key
          wide: slot.modelData.wide
          z: mouse.drag.active ? 10 : 0
          property int index: slot.index
          Drag.active: mouse.drag.active
          Drag.keys: ["tile"]
          Drag.hotSpot.x: width / 2
          Drag.hotSpot.y: height / 2
          onClick: {
            if (root.editing) root.selected = root.selected === key ? "" : key
            else if (state.enabled) root.activated(key)
          }
          // A compact tile shows only its icon: the name and state on hover.
          ToolTip.visible: mouse.containsMouse && !root.editing && !face.wide
          ToolTip.text: face.action.title + (face.state.detail ? " · " + face.state.detail : "")

          MouseArea {
            id: mouse
            anchors.fill: parent
            hoverEnabled: true
            cursorShape: root.editing ? Qt.OpenHandCursor : face.usable ? Qt.PointingHandCursor : Qt.ArrowCursor
            drag.target: root.editing ? face : null
            onClicked: face.click()
            onReleased: {
              if (!drag.active) return
              face.Drag.drop()
              face.x = 0
              face.y = 0
            }
          }
        }

        DropArea {
          anchors.fill: parent
          keys: ["tile"]
          onDropped: function(drop) {
            var from = drop.source.index
            if (from !== slot.index) root.edited(Tiles.move(root.tiles, from, slot.index))
          }
        }
      }
    }
  }

  // The selected tile's buttons, which also do what dragging does.
  RowLayout {
    visible: root.editing && root.selected !== ""
    spacing: 8
    readonly property int at: root.tiles.findIndex(function(t) { return t.key === root.selected })
    CommandButton {
      text: "←"
      Accessible.name: qsTr("Move earlier")
      enabled: parent.at > 0
      onClicked: root.edited(Tiles.move(root.tiles, parent.at, parent.at - 1))
    }
    CommandButton {
      text: "→"
      Accessible.name: qsTr("Move later")
      enabled: parent.at >= 0 && parent.at < root.tiles.length - 1
      onClicked: root.edited(Tiles.move(root.tiles, parent.at, parent.at + 1))
    }
    CommandButton {
      text: parent.at >= 0 && root.tiles[parent.at].wide ? qsTr("Make compact") : qsTr("Make wide")
      onClicked: root.edited(Tiles.resize(root.tiles, root.selected))
    }
    CommandButton {
      text: qsTr("Remove")
      onClicked: { root.edited(Tiles.remove(root.tiles, root.selected)); root.selected = "" }
    }
  }

  Body {
    visible: root.editing
    font.pixelSize: 13
    text: root.tiles.length === 0 ? qsTr("No quick actions: add some below.")
      : qsTr("Drag a tile onto another to move it; click one to resize or remove it.")
  }

  Section { visible: root.editing && Tiles.unused(root.tiles).length > 0; label: qsTr("add") }
  Flow {
    visible: root.editing
    Layout.fillWidth: true
    spacing: root.gap
    Repeater {
      model: root.editing ? Tiles.unused(root.tiles) : []
      delegate: Tile {
        required property var modelData
        key: modelData.key
        adding: true
        onClick: root.edited(Tiles.add(root.tiles, key))
        MouseArea {
          anchors.fill: parent
          cursorShape: Qt.PointingHandCursor
          onClicked: parent.click()
        }
      }
    }
  }
}
