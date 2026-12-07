QT += core gui network qml quick quickcontrols2 dbus

CONFIG += c++17 release
TARGET = omnilink
TEMPLATE = app

HEADERS += src/daemon.h src/theme.h
SOURCES += src/main.cpp src/daemon.cpp src/theme.cpp

RESOURCES += src/resources.qrc
