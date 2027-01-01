import XCTest

#if targetEnvironment(simulator)
  final class RadioLayoutTests: XCTestCase {
    func testBluetoothPickerLabels() {
      let app = XCUIApplication()
      app.launchArguments = ["-pickerPreview"]
      app.launch()
      for label in ["TID-MIC123ABC · Button 1", "TID-MIC123ABC · Button 2", "ASB123ABC"] {
        let row = app.buttons[label]
        XCTAssertTrue(row.waitForExistence(timeout: 5), label)
        XCTAssertEqual(row.label, label)
        XCTAssertTrue(row.isHittable, label)
      }
      XCTAssertFalse(app.buttons["TID-MIC123ABC"].exists)
    }
    func testFavoriteDuplicate() {
      continueAfterFailure = false
      let app = XCUIApplication()
      app.launchArguments = ["-licensed", "YES", "-welcomed", "YES", "-layoutPage", "1",
                             "-draftTest", "-editFavorites"]
      app.launch()
      let add = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Add favorite")).firstMatch
      XCTAssertTrue(add.waitForExistence(timeout: 6))
      add.tap()
      let number = app.textFields["Talkgroup number"].firstMatch
      XCTAssertTrue(number.waitForExistence(timeout: 3))
      number.tap()
      number.typeText("91")
      let save = app.buttons["Save"].firstMatch
      save.tap()
      let duplicate = app.staticTexts["That destination is already saved."].firstMatch
      XCTAssertTrue(duplicate.waitForExistence(timeout: 3))
      let name = app.textFields["Name (optional)"].firstMatch
      name.tap()
      name.typeText("Club")
      save.tap()
      XCTAssertTrue(duplicate.exists)
      app.buttons["Cancel"].firstMatch.tap()
      let original = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Worldwide")).firstMatch
      XCTAssertTrue(original.waitForExistence(timeout: 3))
      original.tap()
      XCTAssertTrue(name.waitForExistence(timeout: 3))
      XCTAssertEqual(name.value as? String, "Worldwide")
      name.tap()
      name.typeText(" net")
      save.tap()
      XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Worldwide net"))
        .firstMatch.waitForExistence(timeout: 3))
    }

    func testTabletDesk() throws {
      let device = XCUIDevice.shared
      defer { device.orientation = .portrait }
      continueAfterFailure = false
      let app = XCUIApplication()
      app.launchArguments = ["-licensed", "YES", "-welcomed", "YES", "-listenOnly", "NO",
        "-call", "N0XYZ", "-radioLayoutPreview", "-dmrDirectory", "NO", "-homeGrid", "EM10",
        "-draftTest", "-tabletMapPreview"]
      app.launch()
      device.orientation = .landscapeLeft
      guard app.frame.width >= 960 else { throw XCTSkip("Needs a wide iPad") }
      let globe = app.buttons["Open contact globe"].firstMatch
      func capture(_ name: String) {
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
      }
      XCTAssertTrue(globe.waitForExistence(timeout: 6))
      let talk = app.buttons["Hold to transmit"].firstMatch
      XCTAssertTrue(talk.isHittable)
      XCTAssertLessThan(app.buttons["Home"].firstMatch.frame.maxX, talk.frame.minX)
      XCTAssertLessThan(talk.frame.maxX, globe.frame.minX)
      XCTAssertTrue(app.staticTexts["N0ABC · FN31"].firstMatch.waitForExistence(timeout: 3))
      XCTAssertTrue(app.buttons["View all recently heard"].firstMatch.isHittable)
      XCTAssertTrue(app.buttons["RECEIVING"].exists)
      capture("Landscape")
      app.buttons["Favorites"].firstMatch.tap()
      XCTAssertTrue(app.buttons["Edit"].firstMatch.isHittable)
      capture("Favorites")
      app.buttons["Logbook"].firstMatch.tap()
      XCTAssertTrue(globe.waitForExistence(timeout: 3))
      capture("Logbook")
      app.buttons["Settings"].firstMatch.tap()
      app.buttons["Radio"].firstMatch.tap()
      capture("Settings")
      XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Push to talk'")).firstMatch.exists)
      app.buttons["Home"].firstMatch.tap()
      globe.tap()
      XCTAssertTrue(app.navigationBars.buttons.firstMatch.waitForExistence(timeout: 4))
      app.navigationBars.buttons.firstMatch.tap()
      device.orientation = .portrait
      XCTAssertTrue(globe.waitForNonExistence(timeout: 5))
      XCTAssertTrue(talk.isHittable)
      XCTAssertTrue(app.buttons["RECEIVING"].exists)
      device.orientation = .landscapeLeft
      app.launchArguments += ["-radioWindow", "960", "500"]
      app.launch()
      XCTAssertTrue(globe.waitForExistence(timeout: 5))
      XCTAssertTrue(talk.isHittable)
      XCTAssertTrue(app.buttons["Disconnect"].firstMatch.isHittable)
      XCTAssertTrue(app.buttons["View all recently heard"].firstMatch.isHittable)
      capture("CompactDesk")
    }

    func testWindowChanges() throws {
      continueAfterFailure = false
      let app = XCUIApplication()
      let args = ["-licensed", "YES", "-welcomed", "YES", "-listenOnly", "NO",
                  "-call", "N0XYZ", "-radioLayoutPreview", "-dmrDirectory", "NO", "-recordReceived", "YES"]
      app.launchArguments = args
      app.launch()
      let device = XCUIDevice.shared
      defer { device.orientation = .portrait }
      func checkControls() {
        XCTAssertTrue(app.buttons["RECEIVING"].waitForExistence(timeout: 5))
        let talk = app.buttons["Hold to transmit"].firstMatch
        XCTAssertTrue(talk.isHittable)
        XCTAssertTrue(app.buttons["Direct Tune"].firstMatch.isHittable)
        XCTAssertTrue(app.staticTexts["Station call sign"].firstMatch.isHittable)
        for name in ["Skip", "Mute", "Disconnect", "Home", "Favorites", "Logbook", "Settings"] {
          let button = app.buttons[name].firstMatch
          XCTAssertTrue(button.isHittable, name)
          if app.buttons["Open contact globe"].firstMatch.exists && ["Home", "Favorites", "Logbook", "Settings"].contains(name) {
            XCTAssertLessThan(button.frame.maxX, talk.frame.minX, name)
          } else {
            XCTAssertLessThanOrEqual(talk.frame.maxY, button.frame.minY, name)
          }
        }
      }
      device.orientation = .portrait
      checkControls()
      device.orientation = .landscapeLeft
      checkControls()
      let wide = app.frame.width > 960
      device.orientation = .portrait
      checkControls()
      // iPad windowing can leave the app in portrait after device rotation.
      // Exercise both divisions even when the landscape fixture won't fit.
      guard wide || (app.frame.width >= 760 && app.frame.height >= 800) else {
        throw XCTSkip("Fold fixtures need a larger simulator window")
      }
      let width = wide ? "951" : "740"
      // Xcode Duo profile, pixels divided by the 3x scale. These are
      // window constraints only. The host still supplies its own safe areas.
      var shapes = [["320","610"], ["568","274"], ["466","678"], ["678","466"],
                    [width,"669","-verticalDivision"], ["669","760","-horizontalDivision"]]
      if wide { shapes.append(["951","669"]) }
      if app.frame.height >= 951 && app.frame.width >= 669 {
        app.launchArguments = args + ["-radioWindow","669","951"]
        app.launch()
        checkControls()
      }
      if wide { device.orientation = .landscapeLeft }
      for shape in shapes {
        app.launchArguments = args + ["-radioWindow"] + shape
        app.launch()
        checkControls()
        let snapshot = app.buttons["Receive snapshot"].firstMatch
        let talk = app.buttons["Hold to transmit"].firstMatch
        if shape.contains("-horizontalDivision") {
          XCTAssertTrue(snapshot.isHittable)
          XCTAssertGreaterThanOrEqual(talk.frame.minY - snapshot.frame.maxY, 40)
        }
        if shape.contains("-verticalDivision") {
          XCTAssertTrue(snapshot.isHittable)
          XCTAssertLessThan(snapshot.frame.maxX, app.frame.midX - 20)
          XCTAssertGreaterThan(talk.frame.minX, app.frame.midX + 20)
          guard wide else { continue }
          device.orientation = .portrait
          checkControls()
          XCTAssertLessThan(app.buttons["Hold to transmit"].firstMatch.frame.width, 360)
          XCTAssertTrue(app.staticTexts["N0ABC"].firstMatch.exists)
          device.orientation = .landscapeLeft
          checkControls()
          XCTAssertGreaterThan(talk.frame.minX, app.frame.midX + 20)
        }
      }
    }

    func testTouchPTT() {
      continueAfterFailure = false
      let app = XCUIApplication()
      app.launchArguments = ["-licensed", "YES", "-welcomed", "YES", "-listenOnly", "NO",
                             "-call", "N0XYZ", "-radioLayoutPreview", "-dmrDirectory", "NO"]
      func button(_ title: String) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", title)).firstMatch
      }
      func tap(_ title: String) {
        let item = button(title)
        XCTAssertTrue(item.waitForExistence(timeout: 5), title)
        if !item.isHittable { app.swipeUp() }
        item.tap()
      }
      func openOptions() {
        tap("Settings")
        tap("Push to talk")
        tap("On-screen PTT")
        XCTAssertTrue(button("Auto").waitForExistence(timeout: 3))
      }
      app.launch()
      openOptions()
      tap("Hide")
      XCTAssertTrue(button("Hide").isSelected)
      tap("Home")
      XCTAssertTrue(app.buttons["RECEIVING"].waitForExistence(timeout: 4))
      XCTAssertFalse(button("Hold to transmit").exists)
      app.terminate()
      app.launch()
      XCTAssertTrue(app.buttons["RECEIVING"].waitForExistence(timeout: 5))
      XCTAssertFalse(button("Hold to transmit").exists)
      openOptions()
      XCTAssertTrue(button("Hide").isSelected)
      tap("Always show")
      XCTAssertTrue(button("Always show").isSelected)
      tap("Home")
      XCTAssertTrue(button("Hold to transmit").waitForExistence(timeout: 4))
      openOptions()
      tap("Auto")
      XCTAssertTrue(button("Auto").isSelected)
      tap("Home")
      XCTAssertTrue(button("Hold to transmit").waitForExistence(timeout: 4))
    }
    func testActiveLayout() {
      let app = XCUIApplication()
      app.launchArguments = ["-licensed", "YES", "-welcomed", "YES", "-listenOnly", "NO",
                             "-call", "N0XYZ", "-interfaceSize", "Extra large", "-touchPTTMode", "Auto",
                             "-recordReceived", "YES", "-radioLayoutPreview", "-dmrDirectory", "NO"]
      app.launch()
      XCTAssertTrue(app.buttons["RECEIVING"].waitForExistence(timeout: 5))
      XCTAssertTrue(app.staticTexts["N0ABC"].firstMatch.exists)
      XCTAssertFalse(app.staticTexts["PTT enabled"].exists)
      let rec = app.descendants(matching: .any)["Recording enabled"].firstMatch
      XCTAssertTrue(rec.exists)
      let station = app.staticTexts["Station call sign"]
      let clock = app.staticTexts["UTC clock"]
      XCTAssertEqual(station.label, "N0XYZ")
      XCTAssertTrue(station.isHittable)
      XCTAssertLessThan(station.frame.maxX, rec.frame.minX)
      XCTAssertLessThan(rec.frame.maxX, clock.frame.minX)
      XCTAssertGreaterThan(rec.frame.midY, app.buttons["Disconnect"].firstMatch.frame.midY)
      let talk = app.buttons["Hold to transmit"].firstMatch
      XCTAssertTrue(talk.exists)
      let heard = app.buttons["View all recently heard"]
      let log = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Log N0ABC")).firstMatch
      XCTAssertTrue(log.exists && heard.exists)
      XCTAssertLessThanOrEqual(log.frame.maxY, heard.frame.minY)
      XCTAssertLessThanOrEqual(heard.frame.maxY, talk.frame.minY)
      for name in ["Skip", "Mute", "Disconnect"] {
        let button = app.buttons[name].firstMatch
        XCTAssertTrue(button.exists)
        XCTAssertLessThanOrEqual(talk.frame.maxY, button.frame.minY)
      }
      let stats = app.buttons["Receive snapshot"]
      XCTAssertTrue(stats.waitForExistence(timeout: 3))
      stats.tap()
      XCTAssertTrue(app.navigationBars["Receive snapshot"].waitForExistence(timeout: 3))
      XCTAssertTrue(app.staticTexts["Average RX"].exists)
      XCTAssertTrue(app.staticTexts["After leveling"].exists)
      XCTAssertTrue(app.staticTexts["Received packets"].exists)
      app.buttons["Done"].firstMatch.tap()
    }
    func testDraftStaysLocal() {
      continueAfterFailure = false
      let app = XCUIApplication()
      app.launchArguments = ["-licensed", "YES", "-welcomed", "YES", "-layoutPage", "2",
                             "-call", "N0TST", "-draftTest"]
      app.launch()
      let add = app.buttons["Add"].firstMatch
      XCTAssertTrue(add.waitForExistence(timeout: 5))
      add.tap()
      let field = app.textFields["Call sign"].firstMatch
      XCTAssertTrue(field.waitForExistence(timeout: 3))
      field.tap()
      field.typeText("N0XYZ")
      app.buttons["Save draft on this device"].firstMatch.tap()
      let draft = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "N0XYZ")).firstMatch
      XCTAssertTrue(draft.waitForExistence(timeout: 4))
      XCTAssertFalse(app.buttons["Export saved contacts"].firstMatch.isEnabled)
      app.buttons["Saved"].firstMatch.tap()
      XCTAssertFalse(draft.exists)
      app.buttons["Drafts"].firstMatch.tap()
      draft.tap()
      app.buttons["Discard draft"].firstMatch.tap()
      XCTAssertTrue(add.waitForExistence(timeout: 3))
      XCTAssertFalse(draft.exists)
      app.buttons["Saved"].firstMatch.tap()
    }
    func testTabsAndLogbook() {
      continueAfterFailure = false
      let app = XCUIApplication()
      app.launchArguments = ["-licensed", "YES", "-welcomed", "YES", "-testTuneDirectory"]
      app.launch()
      func tap(_ label: String) {
        let button = app.buttons[label].firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 4), label)
        button.tap()
      }
      let tabs = ["Home", "Favorites", "Logbook", "Settings"].map { app.buttons[$0].firstMatch }
      XCTAssertTrue(tabs[0].waitForExistence(timeout: 6))
      for i in tabs.indices {
        XCTAssertTrue(tabs[i].isHittable)
        XCTAssertGreaterThanOrEqual(tabs[i].frame.height, 44)
        if i > 0 { XCTAssertGreaterThan(tabs[i].frame.minX, tabs[i - 1].frame.minX) }
      }
      tap("Favorites")
      tap("Edit")
      tap("Done")
      tap("Logbook")
      let globe = app.buttons["Contact globe"].firstMatch
      XCTAssertTrue(globe.waitForExistence(timeout: 3))
      let original = globe.frame
      XCTAssertGreaterThan(original.midX, app.frame.midX)
      XCTAssertLessThan(original.midY, app.buttons["Contacts"].firstMatch.frame.midY)
      tap("Recordings")
      XCTAssertEqual(globe.frame, original)
      tap("Contact globe")
      XCTAssertTrue(app.navigationBars["Contact globe"].waitForExistence(timeout: 3))
      tap("Settings")
      tap("Interface size")
      XCTAssertTrue(app.navigationBars["Interface size"].waitForExistence(timeout: 3))
      tap("Home")
      tap("Direct Tune")
      let field = app.textFields["Destination"].firstMatch
      XCTAssertTrue(field.waitForExistence(timeout: 3))
      XCTAssertLessThan(field.frame.midY, app.buttons["Network"].firstMatch.frame.midY)
      XCTAssertLessThan(app.buttons["Select"].firstMatch.frame.midY, tabs[0].frame.midY)
      tap("Browse BrandMeister talkgroups")
      let group = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Test group 91")).firstMatch
      XCTAssertTrue(group.waitForExistence(timeout: 4))
      group.tap()
      XCTAssertTrue(app.buttons["Select · TG 91"].waitForExistence(timeout: 3))
      tap("Browse BrandMeister talkgroups")
      tap("Private echo test · Parrot 9990")
      XCTAssertTrue(app.buttons["Select · Private Parrot 9990"].waitForExistence(timeout: 3))
      tap("Cancel")
      tap("Direct Tune")
      tap("Logbook")
      XCTAssertTrue(globe.waitForExistence(timeout: 3))
    }
  }
#endif
