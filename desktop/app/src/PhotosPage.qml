import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// A phone's photos (feature 5.5): newest first, 30 at a time as thumbnails
// the phone makes; clicking one fetches it into ~/Pictures/OmniLink. The
// phone decides whether this computer may browse at all.
ColumnLayout {
  id: page
  spacing: 12

  readonly property var phone: {
    for (var i = 0; i < daemon.phones.length; i++)
      if (daemon.phones[i].id === win.phoneId) return daemon.phones[i]
    return null
  }
  readonly property bool connected: !!phone && phone.connected
  property var photos: []
  property bool loading: false
  property bool more: false
  property string error: ""
  property string fetchError: ""
  // Ids asked for in this visit, so a tile can say so.
  property var fetched: ({})
  readonly property var transfer: phone ? daemon.transfers[phone.id] || null : null

  function load(before) {
    if (!connected || loading) return
    loading = true
    error = ""
    daemon.loadPhotos(phone.id, before)
  }

  function fetch(photo) {
    fetchError = daemon.fetchPhoto(phone.id, photo.id)
    if (fetchError === "") {
      var copy = Object.assign({}, fetched)
      copy[photo.id] = true
      fetched = copy
    }
  }

  Component.onCompleted: load(0)
  onConnectedChanged: if (connected && photos.length === 0) load(0)

  Connections {
    target: daemon
    function onPhotosLoaded(id, before, list, error) {
      if (!page.phone || id !== page.phone.id) return
      page.loading = false
      page.error = error
      if (error !== "") return
      page.photos = before === 0 ? list : page.photos.concat(list)
      page.more = list.length === 30
    }
  }

  Header {
    title: qsTr("Photos")
    subtitle: page.phone ? page.phone.name + (page.connected ? "" : " · " + qsTr("not connected")) : ""
    CommandButton {
      flat: true
      lineIcon: "back"
      text: qsTr("Back")
      onClicked: win.page = "phone"
    }
  }

  Card {
    visible: !page.connected || page.error !== "" || (page.loading && page.photos.length === 0)
    Body {
      text: !page.connected ? qsTr("The phone needs to be connected to show its photos.")
        : page.loading ? qsTr("Asking the phone for its photos…")
        : page.error.indexOf("off for this computer") >= 0
          ? qsTr("The phone does not let this computer browse its photos. Turn it on in the OmniLink app on the phone: Plugins, Photos, “can browse your photos”.")
        : page.error
      color: page.error !== "" && page.error.indexOf("off for this computer") < 0 ? theme.error : theme.text
    }
    CommandButton {
      visible: page.connected && page.error !== ""
      text: qsTr("Try again")
      onClicked: page.load(0)
    }
  }

  Body {
    visible: page.photos.length > 0
    text: page.transfer && page.transfer.active
      ? qsTr("Fetching %1…").arg(page.transfer.name !== "" ? page.transfer.name : qsTr("a photo"))
      : page.fetchError !== "" ? page.fetchError
      : qsTr("Click a photo to save it in Pictures/OmniLink on this computer.")
    color: page.fetchError !== "" ? theme.error : theme.dim
  }

  Flow {
    Layout.fillWidth: true
    spacing: 8
    Repeater {
      model: page.photos
      delegate: AbstractButton {
        id: tile
        required property var modelData
        readonly property bool asked: !!page.fetched[modelData.id]
        width: 136
        height: 136
        hoverEnabled: true
        enabled: page.connected
        onClicked: page.fetch(modelData)
        ToolTip.visible: hovered
        ToolTip.delay: 500
        ToolTip.text: modelData.name + "\n" + new Date(modelData.taken).toLocaleString(Qt.locale(), Locale.ShortFormat)
          + " · " + (modelData.size / 1000000).toFixed(1) + " MB"
        Accessible.name: modelData.name

        background: Rectangle {
          radius: Math.min(6, theme.radius)
          color: theme.card
          border.width: tile.visualFocus || tile.hovered || tile.asked ? 2 : 1
          border.color: tile.asked ? theme.accent : tile.visualFocus || tile.hovered ? theme.text : theme.line
          clip: true
          Image {
            anchors.fill: parent
            anchors.margins: 2
            source: tile.modelData.thumbnail
            fillMode: Image.PreserveAspectCrop
            asynchronous: true
          }
          Mono {
            visible: tile.modelData.thumbnail === ""
            anchors.centerIn: parent
            width: parent.width - 16
            text: tile.modelData.name
            elide: Text.ElideMiddle
            horizontalAlignment: Text.AlignHCenter
            color: theme.dim
            font.pixelSize: 11
          }
        }
      }
    }
  }

  CommandButton {
    visible: page.more
    enabled: !page.loading && page.connected
    text: page.loading ? qsTr("Loading…") : qsTr("Show older photos")
    onClicked: page.load(page.photos[page.photos.length - 1].id)
  }
}
