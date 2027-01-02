#pragma once

#include "camera-presets.hpp"
#include <QMap>
#include <QSet>
#include <QString>
#include <QStringList>
#include <mutex>
#include <optional>
#include <utility>
#include <vector>

namespace scene_presets {

struct PendingRecall {
  QString scene;
  QString preset;
  camera_presets::Generation::Ticket ticket;
};

struct RecallAction {
  QString source_uuid;
  QString preset_name;
  camera_presets::Generation::Ticket ticket;
};

// Coordinates scene-bound preset recall:
// - Fast scene changes invalidate all earlier scene recalls immediately via the
//   dock's monotonic scene generation counter; stale workers/results are dropped.
// - Per-camera generation counters ensure manual adjustments after recall win
//   and are kept for the remainder of the active scene without cancelling other
//   cameras' recalls. Switching away and back to the scene recalls again.
// - Cameras offline at scene change are remembered as pending recalls and
//   applied once they come online if still on the same scene and not edited.
// - Renamed scenes migrate bindings by OBS scene UUID; deleted scenes within
//   the same scene collection are pruned while cached in memory until the
//   collection changes or OBS restarts so OBS Undo restores their links.
// - Reconcile is suspended across scene collection switches and disabled on
//   exit so partial teardown lists never prune saved scene links.
class RecallCoordinator {
 public:
  // Called synchronously on SCENE_COLLECTION_CHANGING and SCENE_COLLECTION_CLEANUP.
  void suspend_reconcile() {
    std::lock_guard<std::mutex> lock(mutex_);
    suspended_ = true;
  }

  // Called on the UI thread when SCENE_COLLECTION_CHANGED completes.
  // Resets the active collection baseline so the next reconcile adopts the new
  // collection without pruning bindings from the previous collection.
  void resume_reconcile() {
    std::lock_guard<std::mutex> lock(mutex_);
    suspended_ = false;
    has_collection_ = false;
    seen_in_collection_.clear();
    deleted_scenes_cache_.clear();
  }

  // Called synchronously on OBS_FRONTEND_EVENT_EXIT / teardown.
  void begin_exit() {
    std::lock_guard<std::mutex> lock(mutex_);
    exiting_ = true;
    suspended_ = true;
    pending_.clear();
    deleted_scenes_cache_.clear();
  }

  // Resets coordinator state for a fresh dock lifecycle.
  void reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    pending_.clear();
    seen_in_collection_.clear();
    deleted_scenes_cache_.clear();
    active_collection_.clear();
    has_collection_ = false;
    suspended_ = false;
    exiting_ = false;
  }

  // Called when the user or automation manually changes a camera setting or
  // applies a preset. Cancels any pending or in-flight scene recall for that
  // camera and keeps the manual change for the rest of the current scene.
  camera_presets::Generation::Ticket record_manual_change(const QString &source_uuid) {
    if (source_uuid.isEmpty()) return {};
    std::lock_guard<std::mutex> lock(mutex_);
    pending_.remove(source_uuid);
    return camera_generations_[source_uuid].advance();
  }

  // Computes which cameras should be recalled now vs queued as pending when
  // `scene_name` goes live. `is_online(uuid)` returns true when the camera is
  // currently receiving and controllable (non-manual SRT).
  template <typename IsOnline>
  std::vector<RecallAction> plan_scene_recall(const QString &scene_name,
                                              const QMap<QString, QString> &scene_links,
                                              const QMap<QString, QJsonObject> &presets,
                                              const camera_presets::Generation::Ticket &scene_ticket,
                                              IsOnline is_online) {
    std::vector<RecallAction> immediate;
    if (!scene_ticket.current()) return immediate;
    std::lock_guard<std::mutex> lock(mutex_);
    // Any pending offline recall from a previous scene is superseded.
    pending_.clear();
    for (auto it = scene_links.cbegin(); it != scene_links.cend(); ++it) {
      const QString &uuid = it.key();
      const QString &preset_name = it.value();
      if (!presets.contains(preset_name)) continue;
      const auto ticket = scene_ticket.combined(camera_generations_[uuid].advance());
      if (is_online(uuid)) {
        immediate.push_back({uuid, preset_name, ticket});
      } else {
        pending_.insert(uuid, {scene_name, preset_name, ticket});
      }
    }
    return immediate;
  }

  // Called when a camera becomes online (receiving & non-manual). Returns a
  // RecallAction if a pending recall for the active scene is still valid.
  std::optional<RecallAction> consume_pending_online(const QString &source_uuid,
                                                     const QString &active_scene,
                                                     const camera_presets::Library &library) {
    std::lock_guard<std::mutex> lock(mutex_);
    const auto it = pending_.find(source_uuid);
    if (it == pending_.end()) return std::nullopt;
    const PendingRecall item = it.value();
    pending_.erase(it);
    if (!item.ticket.current() || item.scene != active_scene) return std::nullopt;
    if (library.lookup(active_scene, source_uuid) != item.preset ||
        !library.presets.contains(item.preset)) {
      return std::nullopt;
    }
    return RecallAction{source_uuid, item.preset, item.ticket};
  }

  bool has_pending(const QString &source_uuid, const QString &active_scene) const {
    std::lock_guard<std::mutex> lock(mutex_);
    const auto it = pending_.constFind(source_uuid);
    return it != pending_.cend() && it->scene == active_scene && it->ticket.current();
  }

  void clear_pending_for(const QString &source_uuid) {
    std::lock_guard<std::mutex> lock(mutex_);
    pending_.remove(source_uuid);
  }

  void clear_all_pending() {
    std::lock_guard<std::mutex> lock(mutex_);
    pending_.clear();
  }

  // Reconciles OBS scene renames, deletions, and Undo restorations against `library`.
  // `live_scenes` maps scene UUID -> current scene name in OBS.
  // Returns false without modifying `library` while suspended (scene collection
  // switch/cleanup) or exiting.
  bool reconcile_scenes(const QString &collection,
                        const QMap<QString, QString> &live_scenes,
                        camera_presets::Library &library) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (exiting_ || suspended_) return false;
    const bool same_collection = has_collection_ && collection == active_collection_;
    if (!same_collection) deleted_scenes_cache_.clear();
    bool changed = false;

    // 1. Restore links if a previously deleted scene in this collection came back via OBS Undo.
    for (auto it = live_scenes.cbegin(); it != live_scenes.cend(); ++it) {
      const auto cached = deleted_scenes_cache_.find(it.key());
      if (cached == deleted_scenes_cache_.end()) continue;
      auto &dest = library.scenes[it.value()];
      for (auto link = cached.value().cbegin(); link != cached.value().cend(); ++link) {
        if (library.presets.contains(link.value()) && !dest.contains(link.key())) {
          dest.insert(link.key(), link.value());
          changed = true;
        }
      }
      if (!dest.isEmpty()) {
        library.scene_uuids.insert(it.key(), it.value());
        changed = true;
      } else {
        library.scenes.remove(it.value());
      }
      deleted_scenes_cache_.erase(cached);
    }

    // 2. Adopt legacy name-only bindings for live scenes so future renames/deletes are tracked.
    for (auto it = live_scenes.cbegin(); it != live_scenes.cend(); ++it) {
      if (library.scenes.contains(it.value()) && !library.scene_uuids.contains(it.key())) {
        library.scene_uuids.insert(it.key(), it.value());
        changed = true;
      }
    }

    // 3. Migrate bindings for scenes whose UUID is still live under a new name.
    for (auto it = live_scenes.cbegin(); it != live_scenes.cend(); ++it) {
      const QString &uuid = it.key();
      const QString &new_name = it.value();
      const auto tracked = library.scene_uuids.find(uuid);
      if (tracked == library.scene_uuids.end()) continue;
      const QString old_name = tracked.value();
      if (old_name == new_name) continue;
      if (library.scenes.contains(old_name)) {
        auto moved = library.scenes.take(old_name);
        auto &dest = library.scenes[new_name];
        for (auto link = moved.cbegin(); link != moved.cend(); ++link)
          if (!dest.contains(link.key())) dest.insert(link.key(), link.value());
      }
      tracked.value() = new_name;
      for (auto p = pending_.begin(); p != pending_.end(); ++p)
        if (p->scene == old_name) p->scene = new_name;
      changed = true;
    }

    // 4. Prune scenes that disappeared while staying in the same scene collection,
    //    caching their links in memory until collection change or restart for OBS Undo.
    if (same_collection && !live_scenes.isEmpty()) {
      QSet<QString> live_names;
      for (auto it = live_scenes.cbegin(); it != live_scenes.cend(); ++it)
        live_names.insert(it.value());

      for (auto it = seen_in_collection_.cbegin(); it != seen_in_collection_.cend(); ++it) {
        const QString &uuid = it.key();
        if (live_scenes.contains(uuid)) continue;
        const QString tracked_name = library.scene_uuids.value(uuid, it.value());
        library.scene_uuids.remove(uuid);
        if (!live_names.contains(tracked_name) && library.scenes.contains(tracked_name)) {
          deleted_scenes_cache_.insert(uuid, library.scenes.take(tracked_name));
          changed = true;
        }
        for (auto p = pending_.begin(); p != pending_.end();) {
          if (p->scene == tracked_name) p = pending_.erase(p);
          else ++p;
        }
      }
    }

    active_collection_ = collection;
    has_collection_ = true;
    seen_in_collection_ = live_scenes;
    return changed;
  }

 private:
  mutable std::mutex mutex_;
  QMap<QString, camera_presets::Generation> camera_generations_;
  QMap<QString, PendingRecall> pending_;
  QMap<QString, QMap<QString, QString>> deleted_scenes_cache_;  // scene UUID -> (source UUID -> preset)
  QString active_collection_;
  bool has_collection_ = false;
  bool suspended_ = false;
  bool exiting_ = false;
  QMap<QString, QString> seen_in_collection_;
};

// Thread-safe snapshot of the preset library and manual-change coordinator so
// obs-websocket callbacks can inspect presets and invalidate stale recalls
// without touching Qt widgets or blocking on the UI thread.
class SharedPresetStore {
 public:
  void publish(const camera_presets::Library &library) {
    std::lock_guard<std::mutex> lock(mutex_);
    library_ = library;
  }

  camera_presets::Library snapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return library_;
  }

  RecallCoordinator &coordinator() { return coordinator_; }

  void reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    library_ = {};
    coordinator_.reset();
  }

 private:
  mutable std::mutex mutex_;
  camera_presets::Library library_;
  RecallCoordinator coordinator_;
};

inline SharedPresetStore &shared_preset_store() {
  static SharedPresetStore store;
  return store;
}

}  // namespace scene_presets
