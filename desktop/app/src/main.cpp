// omnilink — OmniLink's desktop app: paired phones, pairing, plugins. A D-Bus
// client of the omnilinkd daemon; it has no network connections of its own.

#include <QGuiApplication>
#include <QIcon>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickStyle>
#include <QUrl>

#include "daemon.h"
#include "theme.h"

int main(int argc, char *argv[]) {
    QGuiApplication app(argc, argv);
    app.setApplicationName("omnilink");
    app.setApplicationVersion("0.1.0");

    // Matches the window to omnilink.desktop, so the compositor (Wayland
    // app_id) and the launcher pick up the installed icon.
    app.setDesktopFileName("omnilink");
    app.setWindowIcon(QIcon::fromTheme("omnilink"));

    QQuickStyle::setStyle("Material");

    Theme theme;
    Daemon daemon;

    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty("theme", &theme);
    engine.rootContext()->setContextProperty("daemon", &daemon);
    engine.load(QUrl("qrc:/Main.qml"));
    if (engine.rootObjects().isEmpty())
        return 1;

    return app.exec();
}
