#include "scene-presets.hpp"
#include "contract_helpers.hpp"

#include <QJsonObject>

using namespace camera_presets;
using namespace scene_presets;

static QJsonObject samplePreset(const char *lens, double zoom) {
  return QJsonObject{
      {"lens", lens},
      {"zoom", zoom},
      {"exposureCompensation", 0},
      {"exposureStep", 0.5},
      {"exposureTimeNs", 16'666'666LL},
      {"sensitivityIso", 200},
      {"whiteBalanceMode", 5},
      {"awbLocked", false},
      {"aeLocked", false},
      {"focusLocked", false},
      {"focusDiopters", QJsonValue::Null},
  };
}

int main() {
  Library lib;
  lib.presets["Wide"] = samplePreset("1x", 1.0);
  lib.presets["Close"] = samplePreset("2x", 2.0);
  lib.scenes["Scene A"]["cam-1"] = "Wide";
  lib.scenes["Scene A"]["cam-2"] = "Close";
  lib.scenes["Scene B"]["cam-1"] = "Close";
  lib.track_scene("scene-uuid-a", "Scene A");
  lib.track_scene("scene-uuid-b", "Scene B");

  // Serialization preserves sceneUuids and loads cleanly.
  Library reloaded;
  check(reloaded.load(lib.serialize()));
  check(reloaded.scene_uuids.value("scene-uuid-a") == "Scene A");
  check(reloaded.scenes_for_source("cam-1").size() == 2);
  check(reloaded.scenes_for_source("cam-2").size() == 1);

  Generation scene_gen;
  RecallCoordinator coord;

  // 1. Fast scene changes: latest scene wins, earlier tickets immediately become stale.
  const auto t1 = scene_gen.advance();
  const auto t2 = scene_gen.advance();
  check(!t1.current());
  check(t2.current());
  check(coord.plan_scene_recall("Scene A", lib.scenes.value("Scene A"), lib.presets, t1,
                                [](const QString &) { return true; }).empty());

  // 2. Offline camera at scene change -> queued as pending, applied when it comes online.
  const auto t_a = scene_gen.advance();
  const auto actions_a = coord.plan_scene_recall("Scene A", lib.scenes.value("Scene A"), lib.presets, t_a,
                                                 [](const QString &uuid) {
    return uuid == "cam-1";  // cam-2 is offline
  });
  check(actions_a.size() == 1);
  check(actions_a[0].source_uuid == "cam-1" && actions_a[0].preset_name == "Wide");
  check(actions_a[0].ticket.current());
  check(coord.has_pending("cam-2", "Scene A"));
  check(!coord.has_pending("cam-1", "Scene A"));

  // cam-2 comes online while still on Scene A -> pending recall fires once and clears.
  const auto online_2 = coord.consume_pending_online("cam-2", "Scene A", lib);
  check(online_2.has_value());
  check(online_2->source_uuid == "cam-2" && online_2->preset_name == "Close" && online_2->ticket.current());
  check(!coord.has_pending("cam-2", "Scene A"));
  check(!coord.consume_pending_online("cam-2", "Scene A", lib).has_value());

  // 3. Offline camera does NOT recall if scene changed before it came online.
  const auto t_a2 = scene_gen.advance();
  (void)coord.plan_scene_recall("Scene A", lib.scenes.value("Scene A"), lib.presets, t_a2,
                                [](const QString &) { return false; });
  check(coord.has_pending("cam-1", "Scene A"));
  const auto t_c = scene_gen.advance();
  // Scene C has no bindings for cam-1 or cam-2 -> keeps settings untouched & cancels stale recalls.
  const auto actions_c = coord.plan_scene_recall("Scene C", lib.scenes.value("Scene C"), lib.presets, t_c,
                                                 [](const QString &) { return true; });
  check(actions_c.empty());
  check(!coord.has_pending("cam-1", "Scene A"));
  check(!coord.consume_pending_online("cam-1", "Scene A", lib).has_value());
  check(!coord.consume_pending_online("cam-1", "Scene C", lib).has_value());

  // 4. Manual change after recall cancels only that camera's in-flight/pending recall
  //    without affecting other cameras, and stays in effect until leaving the scene.
  const auto t_a3 = scene_gen.advance();
  const auto both_a = coord.plan_scene_recall("Scene A", lib.scenes.value("Scene A"), lib.presets, t_a3,
                                              [](const QString &) { return true; });
  check(both_a.size() == 2);
  const auto ticket_cam1 = both_a[0].source_uuid == "cam-1" ? both_a[0].ticket : both_a[1].ticket;
  const auto ticket_cam2 = both_a[0].source_uuid == "cam-2" ? both_a[0].ticket : both_a[1].ticket;
  check(ticket_cam1.current() && ticket_cam2.current());

  const auto manual_ticket = coord.record_manual_change("cam-1");
  check(!ticket_cam1.current());  // cam-1's stale scene recall cancelled
  check(ticket_cam2.current());   // cam-2's recall unaffected
  check(manual_ticket.current());

  // Offline cam-2 edited manually before coming online -> pending recall cancelled.
  const auto t_a4 = scene_gen.advance();
  (void)coord.plan_scene_recall("Scene A", lib.scenes.value("Scene A"), lib.presets, t_a4,
                                [](const QString &) { return false; });
  check(coord.has_pending("cam-2", "Scene A"));
  (void)coord.record_manual_change("cam-2");
  check(!coord.has_pending("cam-2", "Scene A"));
  check(!coord.consume_pending_online("cam-2", "Scene A", lib).has_value());

  // Returning to Scene A later recalls cam-1 again.
  const auto t_b = scene_gen.advance();
  const auto actions_b = coord.plan_scene_recall("Scene B", lib.scenes.value("Scene B"), lib.presets, t_b,
                                                 [](const QString &) { return true; });
  check(actions_b.size() == 1 && actions_b[0].preset_name == "Close");
  const auto t_a5 = scene_gen.advance();
  const auto actions_a5 = coord.plan_scene_recall("Scene A", lib.scenes.value("Scene A"), lib.presets, t_a5,
                                                  [](const QString &) { return true; });
  check(actions_a5.size() == 2 && actions_a5[0].ticket.current());

  // 5. Scene rename migrates bindings by UUID, including legacy name-only entries.
  lib.scenes["Legacy Scene"]["cam-1"] = "Wide";  // no scene_uuids entry yet
  QMap<QString, QString> live_col1{
      {"scene-uuid-a", "Scene A"},
      {"scene-uuid-b", "Scene B"},
      {"scene-uuid-legacy", "Legacy Scene"},
  };
  check(coord.reconcile_scenes("Col 1", live_col1, lib));  // adopts Legacy Scene UUID
  check(lib.scene_uuids.value("scene-uuid-legacy") == "Legacy Scene");

  // Rename Scene A -> Interview and Legacy Scene -> Desk
  live_col1["scene-uuid-a"] = "Interview";
  live_col1["scene-uuid-legacy"] = "Desk";
  check(coord.reconcile_scenes("Col 1", live_col1, lib));
  check(!lib.scenes.contains("Scene A") && lib.lookup("Interview", "cam-1") == "Wide");
  check(lib.lookup("Interview", "cam-2") == "Close");
  check(!lib.scenes.contains("Legacy Scene") && lib.lookup("Desk", "cam-1") == "Wide");

  // 6. Scene deletion in the SAME collection prunes bindings, and OBS Undo (same UUID returning) restores them.
  live_col1.remove("scene-uuid-legacy");
  check(coord.reconcile_scenes("Col 1", live_col1, lib));
  check(!lib.scenes.contains("Desk"));
  check(!lib.scene_uuids.contains("scene-uuid-legacy"));
  check(lib.lookup("Interview", "cam-1") == "Wide");

  // OBS Undo restores Desk with the same UUID -> preset links come back automatically.
  live_col1.insert("scene-uuid-legacy", "Desk");
  check(coord.reconcile_scenes("Col 1", live_col1, lib));
  check(lib.lookup("Desk", "cam-1") == "Wide");
  check(lib.scene_uuids.value("scene-uuid-legacy") == "Desk");

  // Delete Desk again before testing collection switch suspension.
  live_col1.remove("scene-uuid-legacy");
  check(coord.reconcile_scenes("Col 1", live_col1, lib));
  check(!lib.scenes.contains("Desk"));

  // 7. Partial scene list during a scene collection switch (SCENE_COLLECTION_CHANGING / CLEANUP)
  //    prunes NOTHING, even when the reported collection name is still "Col 1".
  coord.suspend_reconcile();
  QMap<QString, QString> partial_teardown{{"scene-uuid-b", "Scene B"}};  // Interview missing mid-teardown
  check(!coord.reconcile_scenes("Col 1", partial_teardown, lib));
  check(lib.lookup("Interview", "cam-1") == "Wide");
  check(lib.lookup("Interview", "cam-2") == "Close");
  check(lib.lookup("Scene B", "cam-1") == "Close");

  // Collection switch completes: resume_reconcile clears Undo cache and establishes new baseline
  // without pruning Collection 1's bindings.
  coord.resume_reconcile();
  QMap<QString, QString> live_col2{{"scene-uuid-other", "Other Scene"}};
  check(!coord.reconcile_scenes("Col 2", live_col2, lib));
  check(lib.lookup("Interview", "cam-1") == "Wide");
  check(lib.lookup("Scene B", "cam-1") == "Close");

  // Undo cache was cleared on collection switch, so re-adding old UUID does not resurrect Desk.
  live_col2.insert("scene-uuid-legacy", "Desk");
  check(!coord.reconcile_scenes("Col 2", live_col2, lib));
  check(!lib.scenes.contains("Desk"));

  // 8. OBS exit prunes NOTHING even if queued SCENE_LIST_CHANGED runs with a partial scene list.
  lib.scenes["Other Scene"]["cam-1"] = "Wide";
  check(coord.reconcile_scenes("Col 2", live_col2, lib));  // adopts Other Scene
  coord.begin_exit();
  QMap<QString, QString> exit_partial{{"scene-uuid-legacy", "Desk"}};  // Other Scene missing during exit
  check(!coord.reconcile_scenes("Col 2", exit_partial, lib));
  check(lib.lookup("Other Scene", "cam-1") == "Wide");
  check(lib.lookup("Interview", "cam-1") == "Wide");

  // 9. SharedPresetStore publishes and resets safely.
  SharedPresetStore store;
  store.publish(lib);
  check(store.snapshot().lookup("Interview", "cam-1") == "Wide");
  store.reset();
  check(store.snapshot().presets.isEmpty());
  return 0;
}
