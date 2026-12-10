// OmniLink's line icons on a 24-unit canvas: `stroke` is drawn 2 wide with
// round ends, `fill` is the node dots. Drawn by LineIcon.qml, here and in the
// desktop app; the phone app has its own copies (res/drawable/ic_*.xml).
var paths = {
  "phones": {
    stroke: "M9 3 H15 a2 2 0 0 1 2 2 V19 a2 2 0 0 1 -2 2 H9 a2 2 0 0 1 -2 -2 V5 a2 2 0 0 1 2 -2 Z",
    fill: "M11 17.5 a1 1 0 1 0 2 0 a1 1 0 1 0 -2 0 Z"
  },
  "pair": {
    stroke: "M8.5 9.5 l2.5 2.5 -2.5 2.5 M15.5 9.5 l-2.5 2.5 2.5 2.5",
    fill: "M2.25 12 a2.25 2.25 0 1 0 4.5 0 a2.25 2.25 0 1 0 -4.5 0 Z M17.25 12 a2.25 2.25 0 1 0 4.5 0 a2.25 2.25 0 1 0 -4.5 0 Z"
  },
  "unpair": {
    stroke: "M10.5 9.5 L8 12 L10.5 14.5 M13.5 9.5 L16 12 L13.5 14.5",
    fill: "M2.25 12 a2.25 2.25 0 1 0 4.5 0 a2.25 2.25 0 1 0 -4.5 0 Z M17.25 12 a2.25 2.25 0 1 0 4.5 0 a2.25 2.25 0 1 0 -4.5 0 Z"
  },
  "plugins": {
    stroke: "M9 3 V7 M15 3 V7 M6.5 7 H17.5 V11 a5.5 5.5 0 0 1 -11 0 Z M12 16.5 V21",
    fill: ""
  },
  "settings": {
    stroke: "M4 7 H11 M15 7 H20 M4 17 H7 M11 17 H20 M11 7 a2 2 0 1 0 4 0 a2 2 0 1 0 -4 0 Z M7 17 a2 2 0 1 0 4 0 a2 2 0 1 0 -4 0 Z",
    fill: ""
  },
  "about": {
    stroke: "M3 12 a9 9 0 1 0 18 0 a9 9 0 1 0 -18 0 Z M12 11 V16.5",
    fill: "M10.9 7.75 a1.1 1.1 0 1 0 2.2 0 a1.1 1.1 0 1 0 -2.2 0 Z"
  },
  "back": {
    stroke: "M19 12 H5 M11 6 L5 12 L11 18",
    fill: ""
  },
  "battery": {
    stroke: "M5 7 H17 a2 2 0 0 1 2 2 V15 a2 2 0 0 1 -2 2 H5 a2 2 0 0 1 -2 -2 V9 a2 2 0 0 1 2 -2 Z M21.5 10.5 V13.5 M7 12 H12",
    fill: ""
  },
  "links": {
    stroke: "M9.5 8.5 H7 a3.5 3.5 0 0 0 0 7 H9.5 M14.5 8.5 H17 a3.5 3.5 0 0 1 0 7 H14.5 M9 12 H15",
    fill: ""
  },
  "clipboard-sync": {
    stroke: "M7 4.5 H17 a2 2 0 0 1 2 2 V19 a2 2 0 0 1 -2 2 H7 a2 2 0 0 1 -2 -2 V6.5 a2 2 0 0 1 2 -2 Z M10 3 H14 a1 1 0 0 1 1 1 V5 a1 1 0 0 1 -1 1 H10 a1 1 0 0 1 -1 -1 V4 a1 1 0 0 1 1 -1 Z M9 12 H15 L13 10 M15 16 H9 L11 18",
    fill: ""
  },
  "notifications": {
    stroke: "M7 16.5 V11 a5 5 0 0 1 10 0 V16.5 L18.5 18 H5.5 Z M10.5 20.5 q1.5 1.5 3 0",
    fill: "M17.5 4.5 a2 2 0 1 0 4 0 a2 2 0 1 0 -4 0 Z"
  },
  "presence-lock": {
    stroke: "M4.5 11 H12.5 a1.5 1.5 0 0 1 1.5 1.5 V18.5 a1.5 1.5 0 0 1 -1.5 1.5 H4.5 a1.5 1.5 0 0 1 -1.5 -1.5 V12.5 a1.5 1.5 0 0 1 1.5 -1.5 Z M5.5 11 V8.5 a3 3 0 0 1 6 0 V11 M16.5 15.5 H21 M18.75 13.25 L21 15.5 L18.75 17.75",
    fill: "M7.25 15.5 a1.25 1.25 0 1 0 2.5 0 a1.25 1.25 0 1 0 -2.5 0 Z"
  },
  "remote-input": {
    stroke: "M5 4.5 H19 a2 2 0 0 1 2 2 V17.5 a2 2 0 0 1 -2 2 H5 a2 2 0 0 1 -2 -2 V6.5 a2 2 0 0 1 2 -2 Z M3 15 H21 M12 15 V19.5",
    fill: "M10.25 9.5 a1.75 1.75 0 1 0 3.5 0 a1.75 1.75 0 1 0 -3.5 0 Z"
  },
  "agent-tasks": {
    stroke: "M5 4 H19 a2 2 0 0 1 2 2 V18 a2 2 0 0 1 -2 2 H5 a2 2 0 0 1 -2 -2 V6 a2 2 0 0 1 2 -2 Z M7 9.5 l2.5 2.5 -2.5 2.5 M12 14.5 h5",
    fill: ""
  },
  "sms": {
    stroke: "M6 4 H18 a1.5 1.5 0 0 1 1.5 1.5 V15 a1.5 1.5 0 0 1 -1.5 1.5 H10 L5.5 20 V16.5 H6 a1.5 1.5 0 0 1 -1.5 -1.5 V5.5 A1.5 1.5 0 0 1 6 4 Z",
    fill: "M7.4 10.25 a1.1 1.1 0 1 0 2.2 0 a1.1 1.1 0 1 0 -2.2 0 Z M10.9 10.25 a1.1 1.1 0 1 0 2.2 0 a1.1 1.1 0 1 0 -2.2 0 Z M14.4 10.25 a1.1 1.1 0 1 0 2.2 0 a1.1 1.1 0 1 0 -2.2 0 Z"
  },
  "send-file": {
    stroke: "M11 21 H7.5 a1.5 1.5 0 0 1 -1.5 -1.5 V4.5 a1.5 1.5 0 0 1 1.5 -1.5 H13 L18 8 V12 M13 3 V8 H18 M14 17 H21 M18.5 14.5 L21 17 L18.5 19.5",
    fill: ""
  },
  "send-link": {
    stroke: "M8.5 5 H6.5 a3 3 0 0 0 0 6 H8.5 M12 5 H14 a3 3 0 0 1 0 6 H12 M8 8 H12.5 M14 17 H21 M18.5 14.5 L21 17 L18.5 19.5",
    fill: ""
  },
  "photos": {
    stroke: "M5 4 H19 a2 2 0 0 1 2 2 V18 a2 2 0 0 1 -2 2 H5 a2 2 0 0 1 -2 -2 V6 a2 2 0 0 1 2 -2 Z M3 17 L9 11 L13 15 L15.5 12.5 L21 18",
    fill: "M14.25 8.5 a1.75 1.75 0 1 0 3.5 0 a1.75 1.75 0 1 0 -3.5 0 Z"
  },
  "send-screenshot": {
    stroke: "M3 8 V5 a2 2 0 0 1 2 -2 H8 M16 3 H19 a2 2 0 0 1 2 2 V8 M3 16 V19 a2 2 0 0 0 2 2 H8 M14 14 L20.5 20.5 M20.5 15.5 V20.5 H15.5",
    fill: "M8 10 a2 2 0 1 0 4 0 a2 2 0 1 0 -4 0 Z"
  },
  "ring": {
    stroke: "M4 9.5 H7 L11.5 5.5 V18.5 L7 14.5 H4 Z M15 9 q1.5 3 0 6 M18 6.5 q3.5 5.5 0 11",
    fill: ""
  },
  "stop-ringing": {
    stroke: "M4 9.5 H7 L11.5 5.5 V18.5 L7 14.5 H4 Z M15.5 9.5 L20.5 14.5 M20.5 9.5 L15.5 14.5",
    fill: ""
  }
}
