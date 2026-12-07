import QtQuick
import QtQuick.Layouts

// A section's label, as in the phone app: "# label".
Mono {
  Layout.topMargin: 12
  text: "# " + label
  property string label
  color: theme.dim
  font.pixelSize: 12
}
