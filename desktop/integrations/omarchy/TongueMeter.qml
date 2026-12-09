import QtQuick
import QtQuick.Shapes

// A meter drawn as the chameleon's tongue (4.8), in one colour: the height
// picks the form. From 12 px the chameleon's head shoots the tongue, from 4 px
// it is a thin line with a round tip, below that a line, a gap and a short
// tip. `low` (running out) hollows the tip and dots the track, so it does not
// rest on colour alone; the thinnest form has no room for it. `tongue: false`
// is a plain bar. Also compiled into the desktop app, so it uses nothing of
// Omarchy's.
Item {
  id: meter
  property real fraction: 0
  property color color: "white"
  property bool low: false
  property bool tongue: true

  property real shown: Math.max(0, Math.min(1, fraction || 0))
  Behavior on shown { NumberAnimation { duration: 200 } }

  // The head's own units (72 x 56, the mouth at 65,27), scaled to the height.
  readonly property real unit: height / 56
  readonly property bool headed: tongue && height >= 12
  readonly property bool thin: tongue && height < 4
  readonly property real thickness: headed ? Math.max(1.5, 5 * unit) : tongue && !thin ? height / 2 : height
  readonly property real tipWidth: headed ? Math.max(4, 13 * unit) : thin ? 2.5 * height : height
  readonly property real tipHeight: thin ? height : tipWidth
  readonly property real ring: tongue && low && !thin ? Math.max(1, tipWidth * 3 / 13) : 0
  readonly property real axis: headed ? 27 * unit : height / 2
  // Where the tip's centre is at 0 and now; at 1 the tip touches the right end.
  readonly property real lineStart: headed ? 65 * unit : 0
  readonly property real start: lineStart + tipWidth / 2
  readonly property real end: start + (width - tipWidth / 2 - start) * shown

  // The track, solid or dotted; it does not show through a hollow tip.
  Rectangle {
    visible: !dots.visible
    x: meter.ring > 0 ? Math.min(meter.width, meter.end + meter.tipWidth / 2) : meter.lineStart
    y: meter.axis - height / 2
    width: meter.width - x
    height: meter.thickness
    radius: height / 2
    color: meter.color
    opacity: meter.tongue ? 0.18 : 0.25
  }
  Row {
    id: dots
    visible: meter.headed && meter.low
    x: meter.lineStart
    y: meter.axis - meter.thickness / 2
    spacing: meter.thickness * 0.8
    opacity: 0.35
    Repeater {
      model: dots.visible ? Math.max(0, Math.floor((meter.width - dots.x) / (meter.thickness * 1.8))) : 0
      Rectangle {
        required property int index
        width: meter.thickness
        height: width
        radius: width / 2
        color: meter.color
        // Not `visible`, which would take it out of the Row.
        opacity: dots.x + index * meter.thickness * 1.8 >= meter.end + meter.tipWidth / 2 ? 1 : 0
      }
    }
  }

  // The tongue stops at the edge of a hollow or separate tip.
  Rectangle {
    x: meter.lineStart
    y: meter.axis - height / 2
    width: !meter.tongue ? Math.max(height, meter.width * meter.shown)
      : Math.max(0, meter.end - x - (meter.thin ? meter.tipWidth / 2 + meter.height
        : meter.low ? meter.tipWidth / 2 - meter.ring / 2 : 0))
    height: meter.thickness
    radius: height / 2
    color: meter.color
  }
  Rectangle {
    visible: meter.tongue
    x: meter.end - width / 2
    y: meter.axis - height / 2
    width: meter.tipWidth
    height: meter.tipHeight
    radius: height / 2
    color: meter.ring > 0 ? "transparent" : meter.color
    border.width: meter.ring
    border.color: meter.color
  }

  Shape {
    visible: meter.headed
    preferredRendererType: Shape.CurveRenderer
    transformOrigin: Item.TopLeft
    scale: meter.unit

    ShapePath {
      fillColor: meter.color
      strokeWidth: -1
      fillRule: ShapePath.OddEvenFill
      PathSvg {
        path: "M23 37 C22 21 32 12 43 14 L48 4 L68 24 L61 30 L54 35 C44 39 32 39 23 37 Z "
          + "M49.5 21.5 a5.5 5.5 0 1 0 11 0 a5.5 5.5 0 1 0 -11 0 Z"
      }
    }
    ShapePath {
      fillColor: meter.color
      strokeWidth: -1
      PathSvg {
        path: "M7 48 a5 5 0 1 0 10 0 a5 5 0 1 0 -10 0 Z M57 48 a5 5 0 1 0 10 0 a5 5 0 1 0 -10 0 Z "
          + "M53.7 21.5 a2.3 2.3 0 1 0 4.6 0 a2.3 2.3 0 1 0 -4.6 0 Z"
      }
    }
    ShapePath {
      fillColor: "transparent"
      strokeColor: meter.color
      strokeWidth: 5
      capStyle: ShapePath.RoundCap
      PathSvg { path: "M13 48 H61" }
    }
    ShapePath {
      fillColor: "transparent"
      strokeColor: meter.color
      strokeWidth: 4.5
      capStyle: ShapePath.RoundCap
      joinStyle: ShapePath.RoundJoin
      PathSvg {
        path: "M32 37 L28 42 L30 47 M50 36 L54 41 L52 47 "
          + "M25 33 C17 27 5 29 5 36.5 C5 42 13 43 15 38 C16.5 34.5 12.5 33 10.5 35.5"
      }
    }
  }
}
