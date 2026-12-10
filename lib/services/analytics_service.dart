/// Central, failure-safe access to Firebase Analytics.
///
/// Every analytics call goes through here so that an analytics failure can
/// never break the app UI.
import 'package:firebase_analytics/firebase_analytics.dart';

class AppAnalytics {
  AppAnalytics._();

  static final FirebaseAnalytics _analytics = FirebaseAnalytics.instance;

  /// Attach this to `MaterialApp.navigatorObservers` to get automatic
  /// `screen_view` events for every named route.
  static FirebaseAnalyticsObserver get observer =>
      FirebaseAnalyticsObserver(analytics: _analytics);

  static Future<void> logEvent(
    String name, [
    Map<String, Object> parameters = const <String, Object>{},
  ]) async {
    try {
      await _analytics.logEvent(name: name, parameters: parameters);
    } catch (_) {
      // Analytics must never surface errors to the user.
    }
  }
}
