// Run through bin/test, which gives them a private session bus.
#include <QSignalSpy>
#include <QStandardPaths>
#include <QDBusConnection>
#include <QDBusConnectionInterface>
#include <QDBusContext>
#include <QDBusMessage>
#include <QDBusMetaType>
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QJSEngine>
#include <QTemporaryDir>
#include <QThread>
#include <QtTest>

#include "daemon.h"
#include "theme.h"

// A stand-in for omnilinkd's dev.omnilink.Daemon1, on its own connection and
// thread (the app's calls block, so the fake must answer from elsewhere).
class FakeDaemon : public QObject, protected QDBusContext {
    Q_OBJECT
    Q_CLASSINFO("D-Bus Interface", "dev.omnilink.Daemon1")
    Q_PROPERTY(QString Name READ name)
    Q_PROPERTY(QString Id READ id)
    Q_PROPERTY(bool Pairing READ pairing)

public:
    QString name() const { return "desk"; }
    QString id() const { return "0123456789abcdef"; }
    bool pairing() const { return m_pairing; }

    bool m_pairing = false;
    QString answer;
    QString cancelled;
    QStringList rung;
    QMap<QString, bool> remote{{"aaaa", false}, {"bbbb", true}};
    bool controlling = false;
    QMap<QString, bool> tasks{{"aaaa", false}, {"bbbb", true}};
    bool agentTask = false;
    QMap<QString, bool> views{{"aaaa", false}, {"bbbb", true}};
    bool viewing = false;
    QMap<QString, bool> presence{{"aaaa", false}, {"bbbb", true}};
    QList<qint64> fetched;

public slots:
    QList<Device> Devices() { return {{"aaaa", "Pixel", true}, {"bbbb", "Tablet", false}}; }
    bool Battery(const QString &id, uint &percent, bool &charging) {
        percent = 55;
        charging = false;
        return id == "aaaa";
    }
    bool Clipboard(const QString &id) { return id == "aaaa"; }
    bool Controlling(const QString &id) { return id == "aaaa" && controlling; }
    bool RemoteInput(const QString &id) {
        if (!remote.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        return remote.value(id);
    }
    void SetRemoteInput(const QString &id, bool on) {
        if (!remote.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        else
            remote[id] = on;
    }
    bool AgentTaskRunning(const QString &id) { return id == "aaaa" && agentTask; }
    bool AgentTasks(const QString &id) {
        if (!tasks.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        return tasks.value(id);
    }
    void SetAgentTasks(const QString &id, bool on) {
        if (!tasks.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        else
            tasks[id] = on;
    }
    bool Viewing(const QString &id) { return id == "aaaa" && viewing; }
    bool ScreenView(const QString &id) {
        if (!views.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        return views.value(id);
    }
    void SetScreenView(const QString &id, bool on) {
        if (!views.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        else
            views[id] = on;
    }
    bool PresenceLock(const QString &id) {
        if (!presence.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        return presence.value(id);
    }
    void SetPresenceLock(const QString &id, bool on) {
        if (!presence.contains(id))
            sendErrorReply(QDBusError::InvalidArgs, "no paired device " + id);
        else
            presence[id] = on;
    }
    void SetPairing(bool on) { m_pairing = on; }
    void AnswerPairing(const QString &request, bool accept) { answer = request + (accept ? ":yes" : ":no"); }
    QString SendFile(const QString &, const QString &path) {
        if (!path.startsWith("/"))
            sendErrorReply(QDBusError::InvalidArgs, "the path must be absolute");
        return "t1";
    }
    QString SendScreenshot(const QString &) { return "t2"; }
    void CancelTransfer(const QString &transfer) { cancelled = transfer; }
    void Ring(const QString &id) { ring(id, "ring"); }
    void StopRinging(const QString &id) { ring(id, "stop"); }
    QList<Photo> Photos(const QString &id, qint64 before, uint limit) {
        if (id != "aaaa") {
            sendErrorReply(QDBusError::Failed, "the phone refused: Browsing photos is off for this computer on the phone");
            return {};
        }
        if (before != 0 || limit != 30)
            return {};
        return {{42, "IMG_1.jpg", 1765000000000, 3000000, "/run/user/1000/omnilink/photos/aaaa/42.jpg"},
                {41, "IMG_0.jpg", 1764000000000, 10, ""}};
    }
    void FetchPhoto(const QString &id, qint64 photo) {
        if (id != "aaaa")
            sendErrorReply(QDBusError::InvalidArgs, "device is not connected");
        else
            fetched << photo;
    }
    void SendSms(const QString &, const QString &, const QString &text) {
        if (text == "refuse")
            sendErrorReply(QDBusError::Failed, "The phone refused it: not allowed");
    }
    void SendLink(const QString &, const QString &url) {
        if (!url.startsWith("https://"))
            sendErrorReply(QDBusError::InvalidArgs, "invalid link: only http and https links are supported");
    }

private:
    void ring(const QString &id, const QString &what) {
        if (id != "aaaa")
            sendErrorReply(QDBusError::InvalidArgs, "device is not connected");
        else
            rung << what;
    }
};

class Service {
public:
    Service() : bus(QDBusConnection::connectToBus(QDBusConnection::SessionBus, "fake")) {
        fake.moveToThread(&thread);
        thread.start();
        bus.registerObject(Daemon::Path, &fake, QDBusConnection::ExportAllSlots | QDBusConnection::ExportAllProperties);
        bus.registerService(Daemon::Service);
    }
    ~Service() {
        bus.unregisterService(Daemon::Service);
        bus.unregisterObject(Daemon::Path);
        thread.quit();
        thread.wait();
    }
    void emitSignal(const QString &name, const QVariantList &arguments) {
        auto message = QDBusMessage::createSignal(Daemon::Path, Daemon::Interface, name);
        message.setArguments(arguments);
        bus.send(message);
    }

    QDBusConnection bus;
    QThread thread;
    FakeDaemon fake;
};

class OmniLinkTests : public QObject {
    Q_OBJECT

private slots:
    // Feature 5.5: a page of photos without blocking, the refusal, a fetch.
    void photos() {
        Daemon daemon;
        auto service = std::make_unique<Service>();
        QTRY_VERIFY(daemon.running());
        QSignalSpy loaded(&daemon, &Daemon::photosLoaded);
        daemon.loadPhotos("aaaa", 0);
        QTRY_COMPARE(loaded.size(), 1);
        QCOMPARE(loaded[0][0].toString(), QString("aaaa"));
        QCOMPARE(loaded[0][3].toString(), QString());
        const auto photos = loaded[0][2].toList();
        QCOMPARE(photos.size(), 2);
        const auto first = photos[0].toMap();
        QCOMPARE(first["id"].toLongLong(), 42);
        QCOMPARE(first["name"].toString(), QString("IMG_1.jpg"));
        QCOMPARE(first["taken"].toLongLong(), 1765000000000);
        QCOMPARE(first["thumbnail"].toString(), QString("file:///run/user/1000/omnilink/photos/aaaa/42.jpg"));
        QCOMPARE(photos[1].toMap()["thumbnail"].toString(), QString());

        daemon.loadPhotos("bbbb", 0);
        QTRY_COMPARE(loaded.size(), 2);
        QVERIFY(loaded[1][2].toList().isEmpty());
        QVERIFY(loaded[1][3].toString().contains("off for this computer"));

        QCOMPARE(daemon.fetchPhoto("aaaa", 42), QString());
        QCOMPARE(service->fake.fetched, QList<qint64>{42});
        QCOMPARE(daemon.fetchPhoto("bbbb", 7), QString("device is not connected"));
    }

    // The same string as the daemon's and the phone's tests.
    void inviteUri() {
        QCOMPARE(Daemon::inviteUri("ab12", {"192.168.1.5", "10.0.0.2"}, 47821),
                 QString("omnilink://pair?id=ab12&port=47821&hosts=192.168.1.5,10.0.0.2"));
    }

    void daemonClient() {
        Daemon daemon;
        QVERIFY(!daemon.running());
        QVERIFY(daemon.phones().isEmpty());

        // The daemon appears: the app picks it up and reads everything.
        auto service = std::make_unique<Service>();
        QTRY_VERIFY(daemon.running());
        QCOMPARE(daemon.name(), QString("desk"));
        QCOMPARE(daemon.id(), QString("0123456789abcdef"));
        // The pairing QR code, where qrencode and an address exist (not in CI).
        if (!QStandardPaths::findExecutable("qrencode").isEmpty() && !daemon.addresses().isEmpty())
            QVERIFY(daemon.pairingQr().startsWith("data:image/png;base64,"));
        QCOMPARE(daemon.phones().size(), 2);
        auto pixel = daemon.phones()[0].toMap();
        QCOMPARE(pixel["name"].toString(), QString("Pixel"));
        QVERIFY(pixel["connected"].toBool());
        QVERIFY(pixel["known"].toBool());
        QCOMPARE(pixel["percent"].toUInt(), 55u);
        QVERIFY(pixel["clipboard"].toBool());
        QVERIFY(!daemon.phones()[1].toMap()["connected"].toBool());
        // Remote input is read for every phone, connected or not.
        QVERIFY(!pixel["remoteInput"].toBool());
        QVERIFY(daemon.phones()[1].toMap()["remoteInput"].toBool());

        // SetRemoteInput: saved, then read back; an unknown phone is refused.
        QCOMPARE(daemon.setRemoteInput("aaaa", true), QString());
        QVERIFY(service->fake.remote["aaaa"]);
        QVERIFY(daemon.phones()[0].toMap()["remoteInput"].toBool());
        QCOMPARE(daemon.setRemoteInput("zzzz", true), QString("no paired device zzzz"));
        QCOMPARE(daemon.setRemoteInput("aaaa", false), QString());
        QVERIFY(!daemon.phones()[0].toMap()["remoteInput"].toBool());

        // Controlling: read with the phones, then followed by the signal.
        QVERIFY(!pixel["controlling"].toBool());
        service->fake.controlling = true;
        daemon.refresh();
        QVERIFY(daemon.phones()[0].toMap()["controlling"].toBool());
        service->emitSignal("RemoteInputActive", {"aaaa", false});
        QTRY_VERIFY(!daemon.phones()[0].toMap()["controlling"].toBool());
        service->emitSignal("RemoteInputActive", {"aaaa", true});
        QTRY_VERIFY(daemon.phones()[0].toMap()["controlling"].toBool());
        service->fake.controlling = false;
        service->emitSignal("RemoteInputActive", {"aaaa", false});
        QTRY_VERIFY(!daemon.phones()[0].toMap()["controlling"].toBool());

        // Agent tasks: the setting like remote input's, the running state
        // read with the phones and then followed by the signal.
        QVERIFY(!pixel["agentTasks"].toBool());
        QVERIFY(daemon.phones()[1].toMap()["agentTasks"].toBool());
        QCOMPARE(daemon.setAgentTasks("aaaa", true), QString());
        QVERIFY(service->fake.tasks["aaaa"]);
        QVERIFY(daemon.phones()[0].toMap()["agentTasks"].toBool());
        QCOMPARE(daemon.setAgentTasks("zzzz", true), QString("no paired device zzzz"));
        QVERIFY(!pixel["agentTask"].toBool());
        service->fake.agentTask = true;
        daemon.refresh();
        QVERIFY(daemon.phones()[0].toMap()["agentTask"].toBool());
        service->fake.agentTask = false;
        service->emitSignal("AgentTaskActive", {"aaaa", false});
        QTRY_VERIFY(!daemon.phones()[0].toMap()["agentTask"].toBool());
        service->emitSignal("AgentTaskActive", {"aaaa", true});
        QTRY_VERIFY(daemon.phones()[0].toMap()["agentTask"].toBool());

        // Viewing the screens: the same.
        QVERIFY(!pixel["screenView"].toBool());
        QVERIFY(daemon.phones()[1].toMap()["screenView"].toBool());
        QCOMPARE(daemon.setScreenView("aaaa", true), QString());
        QVERIFY(daemon.phones()[0].toMap()["screenView"].toBool());
        QCOMPARE(daemon.setScreenView("zzzz", true), QString("no paired device zzzz"));
        service->fake.viewing = true;
        daemon.refresh();
        QVERIFY(daemon.phones()[0].toMap()["viewing"].toBool());
        service->fake.viewing = false;
        service->emitSignal("ScreenViewActive", {"aaaa", false});
        QTRY_VERIFY(!daemon.phones()[0].toMap()["viewing"].toBool());

        // The presence lock is read for every phone, connected or not.
        QVERIFY(!pixel["presenceLock"].toBool());
        QVERIFY(daemon.phones()[1].toMap()["presenceLock"].toBool());

        // SetPresenceLock: saved, then read back; an unknown phone is refused.
        QCOMPARE(daemon.setPresenceLock("aaaa", true), QString());
        QVERIFY(service->fake.presence["aaaa"]);
        QVERIFY(daemon.phones()[0].toMap()["presenceLock"].toBool());
        QCOMPARE(daemon.setPresenceLock("zzzz", true), QString("no paired device zzzz"));
        QCOMPARE(daemon.setPresenceLock("aaaa", false), QString());
        QVERIFY(!daemon.phones()[0].toMap()["presenceLock"].toBool());

        // Battery updates come from the signal.
        service->emitSignal("BatteryChanged", {"aaaa", true, 56u, true});
        QTRY_COMPARE(daemon.phones()[0].toMap()["percent"].toUInt(), 56u);
        QVERIFY(daemon.phones()[0].toMap()["charging"].toBool());

        // Pairing: on with a 2-minute countdown, a request, the answer, the end.
        daemon.setPairing(true);
        QVERIFY(daemon.pairing());
        QVERIFY(daemon.pairingDeadline() > QDateTime::currentMSecsSinceEpoch() + 110000);
        service->emitSignal("PairingRequested", {"req1", "Phone", "123456"});
        QTRY_COMPARE(daemon.request()["code"].toString(), QString("123456"));
        daemon.answerPairing(true);
        QCOMPARE(service->fake.answer, QString("req1:yes"));
        QVERIFY(daemon.request()["answered"].toBool());
        service->emitSignal("PairingEnded", {"cccc", "Phone", true});
        QTRY_VERIFY(daemon.request().isEmpty());
        QCOMPARE(daemon.result(), QString("Paired with Phone"));
        QVERIFY(daemon.resultPaired());
        auto changed = QDBusMessage::createSignal(Daemon::Path, "org.freedesktop.DBus.Properties", "PropertiesChanged");
        changed.setArguments({QString(Daemon::Interface), QVariantMap{{"Pairing", false}}, QStringList()});
        service->bus.send(changed);
        QTRY_VERIFY(!daemon.pairing());
        QCOMPARE(daemon.pairingDeadline(), 0);

        // SendLink: the daemon's refusal comes back as the message to show.
        QCOMPARE(daemon.sendLink("aaaa", "example.org"),
                 QString("invalid link: only http and https links are supported"));
        QCOMPARE(daemon.sendLink("aaaa", "https://example.org/"), QString());

        // SendSms answers with a signal; the phone's refusal is the message to show.
        QSignalSpy sms(&daemon, &Daemon::smsEnded);
        daemon.sendSms("aaaa", "555", "hi");
        QTRY_COMPARE(sms.size(), 1);
        QCOMPARE(sms[0], (QVariantList{"aaaa", QString()}));
        daemon.sendSms("aaaa", "555", "refuse");
        QTRY_COMPARE(sms.size(), 2);
        QCOMPARE(sms[1], (QVariantList{"aaaa", "The phone refused it: not allowed"}));

        // Ring and StopRinging; a phone that is not connected is refused.
        QCOMPARE(daemon.ring("aaaa"), QString());
        QCOMPARE(daemon.stopRinging("aaaa"), QString());
        QCOMPARE(daemon.ring("bbbb"), QString("device is not connected"));
        QCOMPARE(service->fake.rung, QStringList({"ring", "stop"}));

        // Files: started here, then followed through the signals.
        QCOMPARE(daemon.sendFile("aaaa", QUrl::fromLocalFile("/tmp/notes.txt")), QString());
        auto transfer = daemon.transfers()["aaaa"].toMap();
        QCOMPARE(transfer["transferId"].toString(), QString("t1"));
        QCOMPARE(transfer["name"].toString(), QString("notes.txt"));
        QVERIFY(transfer["active"].toBool());
        service->emitSignal("TransferProgress", {"t1", "aaaa", qulonglong(5), qulonglong(10)});
        QTRY_COMPARE(daemon.transfers()["aaaa"].toMap()["done"].toDouble(), 5.0);
        daemon.cancelTransfer("aaaa");
        QCOMPARE(service->fake.cancelled, QString("t1"));
        service->emitSignal("TransferEnded", {"t1", "aaaa", false, "cancelled"});
        QTRY_VERIFY(!daemon.transfers()["aaaa"].toMap()["active"].toBool());
        QCOMPARE(daemon.transfers()["aaaa"].toMap()["error"].toString(), QString("cancelled"));
        QCOMPARE(daemon.sendFile("aaaa", QUrl("relative.txt")), QString("the path must be absolute"));
        // One the phone sends shows up from its first signal, without a name.
        service->emitSignal("TransferEnded", {"t9", "aaaa", true, ""});
        QTRY_COMPARE(daemon.transfers()["aaaa"].toMap()["transferId"].toString(), QString("t9"));
        QVERIFY(daemon.transfers()["aaaa"].toMap()["ok"].toBool());
        QCOMPARE(daemon.transfers()["aaaa"].toMap()["name"].toString(), QString());
        QCOMPARE(daemon.sendScreenshot("aaaa"), QString());
        QCOMPARE(daemon.transfers()["aaaa"].toMap()["transferId"].toString(), QString("t2"));

        // The daemon goes away.
        service.reset();
        QTRY_VERIFY(!daemon.running());
        QVERIFY(daemon.phones().isEmpty());
        QVERIFY(daemon.name().isEmpty());
    }

    // The Omarchy bar widget's transfer progress, which has no tests of its own.
    void widgetFollowsTransfers() {
        QFile file(QFINDTESTDATA("../../integrations/omarchy/Transfers.js"));
        QVERIFY(file.open(QIODevice::ReadOnly));
        QJSEngine js;
        QVERIFY(!js.evaluate(file.readAll()).isError());
        const auto result = js.evaluate(R"JS(
            var all = {}, d = "/dev/omnilink/Daemon: dev.omnilink.Daemon1."
            function line(text, now) { all = apply(d + text, all, now); return all ? sum(all) : "other" }
            function check(ok, what) { if (!ok) throw new Error(what) }
            check(apply(d + "DevicesChanged ()", {}, 0) === null, "another signal")
            var s = line("TransferProgress ('a', 'p', uint64 45, uint64 100)", 1000)
            check(s.count === 1 && s.fraction === 0.45 && describe(s) === "45% of 100 B", "one")
            // An id made to look like the end of the line, and one that starts like another.
            s = line("TransferProgress ('a\', uint64 9, uint64 9)', 'p', uint64 5, uint64 100)", 2000)
            check(s.count === 2 && s.done === 50 && s.total === 200, "two")
            s = line("TransferEnded ('a', 'p', true, '')", 2000)
            check(s.count === 1 && s.done === 5, "ended")
            check(sum(live(all, 11999)) !== null && sum(live(all, 12000)) === null, "quiet")
            s = line("TransferProgress ('b', 'p', uint64 0, uint64 0)", 2000)
            check(sum({ b: { done: 0, total: 0 } }).fraction === 1, "empty file")
            for (var i = 0; i < 100; i++) s = line("TransferProgress ('n" + i + "', 'p', uint64 1, uint64 2)", 3000)
            check(s.count === MOST, "no more than MOST")
            check(line("TransferProgress ('n0', 'p', uint64 2, uint64 2)", 3000).done === s.done + 1, "a known one still moves")
            check(describe({ fraction: 0.999, total: 1234567 }) === "99% of 1.2 MB", "size")
            check(describe({ fraction: 1, total: 999999 }) === "100% of 1.0 MB", "rounding")
            "ok"
        )JS");
        QCOMPARE(result.toString(), QString("ok"));
    }

    // The phone page's quick action tiles (Tiles.js).
    void tilesLayoutAndEdits() {
        QFile file(QFINDTESTDATA("../src/Tiles.js"));
        QVERIFY(file.open(QIODevice::ReadOnly));
        QJSEngine js;
        QVERIFY(!js.evaluate(file.readAll()).isError());
        const auto result = js.evaluate(R"JS(
            function check(ok, what) { if (!ok) throw new Error(what) }
            check(format(parse("")) === DEFAULT, "default")
            check(parse("none").length === 0 && format([]) === "none", "none")
            var t = parse("photos:c,teleport:w,ring:w,photos:w")
            check(format(t) === "photos:c,ring:w", "skips unknown and repeated")
            check(format(move(t, 0, 1)) === "ring:w,photos:c", "move")
            check(move(t, 0, 5) === t, "move out of range")
            check(format(add(t, "sms")) === "photos:c,ring:w,sms:w" && add(t, "ring") === t, "add")
            check(format(resize(t, "ring")) === "photos:c,ring:c", "resize")
            check(format(remove(t, "photos")) === "ring:w", "remove")
            check(unused(t).length === actions.length - 2, "unused")
            "ok"
        )JS");
        QCOMPARE(result.toString(), QString("ok"));
    }

    void themeFallsBackToOmniLink() {
        QTemporaryDir dir;
        Theme theme(dir.path());
        QVERIFY(!theme.omarchy());
        QCOMPARE(theme.background(), QString("#08090a"));
        QCOMPARE(theme.card(), QString("#17191c"));
        QCOMPARE(theme.accent(), QString("#7ce3b6"));
        QCOMPARE(theme.accentForeground(), QString("black"));
        QCOMPARE(theme.highlight(), QString("#8b6cff"));
    }

    void themeFollowsOmarchy() {
        QTemporaryDir dir;
        QDir(dir.path()).mkpath("theme");
        write(dir.path() + "/theme/colors.toml",
              "mode = \"light\"\naccent = \"#1e66f5\"\nbackground = \"#ffffff\"\nforeground = \"#000000\"\n"
              "red = \"#d20f39\"\n");
        Theme theme(dir.path());
        QVERIFY(theme.omarchy());
        QVERIFY(theme.light());
        QCOMPARE(theme.accent(), QString("#1e66f5"));
        QCOMPARE(theme.accentForeground(), QString("white"));
        QCOMPARE(theme.error(), QString("#d20f39"));
        QCOMPARE(theme.highlight(), QString("#000000"));
        // Cards are a step from the background toward the text.
        QVERIFY(QColor(theme.card()).lightness() < 255 && QColor(theme.card()).lightness() > 200);

        // A theme switch rewrites the file; the app follows.
        write(dir.path() + "/theme/colors.toml", "accent = \"#112233\"\nbackground = \"#000000\"\nforeground = \"#ffffff\"\n");
        QTRY_COMPARE(theme.accent(), QString("#112233"));
        QVERIFY(!theme.light());
        // Too dark for text on black, so it is lightened there; fills keep it.
        QVERIFY(QColor(theme.accentText()).lightness() > 100);

        // omarchy-theme-set puts a new directory in place of the old one, every time.
        for (const QByteArray accent : {"#445566", "#778899"}) {
            QDir(dir.path()).mkpath("next-theme");
            write(dir.path() + "/next-theme/colors.toml",
                  "accent = \"" + accent + "\"\nbackground = \"#000000\"\nforeground = \"#ffffff\"\n");
            QVERIFY(QDir(dir.path() + "/theme").removeRecursively());
            QVERIFY(QDir(dir.path()).rename("next-theme", "theme"));
            QTRY_COMPARE(theme.accent(), QString(accent));
        }
    }

private:
    static void write(const QString &path, const QByteArray &contents) {
        QFile file(path);
        QVERIFY(file.open(QIODevice::WriteOnly | QIODevice::Truncate));
        file.write(contents);
    }
};

QTEST_GUILESS_MAIN(OmniLinkTests)
#include "omnilink_tests.moc"
