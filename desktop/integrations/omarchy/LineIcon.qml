import QtQuick
import QtQuick.Shapes
import "Icons.js" as Icons

// One of OmniLink's line icons (Icons.js), in one colour. Also compiled into
// the desktop app, so it uses nothing of Omarchy's.
Item {
  id: icon
  property string name: ""
  property color color: "white"
  readonly property var paths: Icons.paths[name] || { stroke: "", fill: "" }
  implicitWidth: 20
  implicitHeight: 20

  Shape {
    width: 24
    height: 24
    preferredRendererType: Shape.CurveRenderer
    transformOrigin: Item.TopLeft
    scale: icon.width / 24

    ShapePath {
      fillColor: "transparent"
      strokeColor: icon.color
      strokeWidth: 2
      capStyle: ShapePath.RoundCap
      joinStyle: ShapePath.RoundJoin
      PathSvg { path: icon.paths.stroke }
    }
    ShapePath {
      fillColor: icon.color
      strokeWidth: -1
      PathSvg { path: icon.paths.fill }
    }
  }
}
