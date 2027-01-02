#pragma once

#include "automation.hpp"
#include <QJsonObject>
#include <obs.h>

void openstream_register_automation();
void openstream_unregister_automation();
void openstream_dock_action(automation::Action action);
void openstream_dock_request(automation::Action action, const QJsonObject &args);
void openstream_camera_action(obs_source_t *source, automation::Action action);
