#pragma once

#include <optional>
#include <string>

struct CameraSafety {
  std::string tier;
  std::optional<double> temperature;
  std::optional<int> percent;
  std::optional<bool> charging;
  std::optional<int> cap_bps;
  bool dimmed = false;
  bool rejected = false;
  bool enabled = true;
  std::string warning;
};
