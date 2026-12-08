QT += core gui network dbus qml testlib
CONFIG += c++17 testcase
TARGET = omnilink_tests
TEMPLATE = app

INCLUDEPATH += ../src

HEADERS += ../src/daemon.h ../src/theme.h
SOURCES += omnilink_tests.cpp ../src/daemon.cpp ../src/theme.cpp
