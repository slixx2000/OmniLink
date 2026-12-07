import QtQuick
import QtQuick.Shapes

// OmniLink's mark, the wire walker: a chameleon on a wire between two nodes,
// from packages/icons (108-unit canvas), in one colour. The same drawing as
// the Omarchy bar widget's.
Item {
  id: mark
  property color color: theme.text
  implicitWidth: 52
  implicitHeight: 39
  // The art spans x 20.75-86 and y 31-80 of the canvas; fit that box.
  readonly property real fit: Math.min(width / 65.25, height / 49)

  Shape {
    preferredRendererType: Shape.CurveRenderer
    transformOrigin: Item.TopLeft
    scale: mark.fit
    x: (mark.width - 65.25 * mark.fit) / 2 - 20.75 * mark.fit
    y: (mark.height - 49 * mark.fit) / 2 - 31 * mark.fit

    ShapePath {
      fillColor: "transparent"
      strokeColor: mark.color
      strokeWidth: 5
      capStyle: ShapePath.RoundCap
      PathSvg { path: "M31 75 H79" }
    }
    ShapePath {
      fillColor: mark.color
      strokeWidth: -1
      fillRule: ShapePath.OddEvenFill
      PathSvg {
        path: "M41 64 C40 48 50 39 61 41 L66 31 L86 51 L79 57 L72 62 C62 66 50 66 41 64 Z "
          + "M67.5 48.5 a5.5 5.5 0 1 0 11 0 a5.5 5.5 0 1 0 -11 0 Z"
      }
    }
    ShapePath {
      fillColor: mark.color
      strokeWidth: -1
      PathSvg {
        path: "M25 75 a5 5 0 1 0 10 0 a5 5 0 1 0 -10 0 Z M75 75 a5 5 0 1 0 10 0 a5 5 0 1 0 -10 0 Z "
          + "M71.7 48.5 a2.3 2.3 0 1 0 4.6 0 a2.3 2.3 0 1 0 -4.6 0 Z"
      }
    }
    ShapePath {
      fillColor: "transparent"
      strokeColor: mark.color
      strokeWidth: 4.5
      capStyle: ShapePath.RoundCap
      joinStyle: ShapePath.RoundJoin
      PathSvg {
        path: "M50 64 L46 69 L48 74 M68 63 L72 68 L70 74 "
          + "M43 60 C35 54 23 56 23 63.5 C23 69 31 70 33 65 C34.5 61.5 30.5 60 28.5 62.5"
      }
    }
  }
}
