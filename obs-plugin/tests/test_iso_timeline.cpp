#include "iso-timeline.hpp"

#include <iostream>

using namespace openstream::iso;

int main() {
  IsoTimeline session;
  session.format = {1920, 1080, 30000, 1001};
  if (session.elapsed(session.origin + std::chrono::milliseconds(500)) != 500000 ||
      session.format.frames(1001000000) != 30000 ||
      !make_fcpxml(session.format, {}, {}).empty()) return 1;
  const IsoClip failed{"Broken", "file:///D:/broken.mp4", 0, 2000000};
  session.finish_clip(failed, -1, 0);
  session.finish_clip(failed, 0, -1);
  session.finish_clip(failed, -1, -1);
  if (!session.clips.empty() || session.failed_finalizations != 3) return 1;
  session.finish_clip({"Wide", "file:///D:/wide%202.mp4", 1501500, 500500}, 0, 0);
  session.finish_clip({"A&B", "file:///D:/a%20&%20b.mp4", 0, 2000000, true, 1280, 720, 60, 1}, 0, 0);
  session.finish_clip({"Wide", "file:///D:/wide.mp4", 500500, 1001000}, 0, 0);
  if (session.clips.size() != 3 || session.failed_finalizations != 3) return 1;
  const auto fast = make_fcpxml({1920, 1080, 60000, 1001},
      {{"Slow", "file:///slow.mp4", 0, 2000000, false, 1920, 1080, 30, 1}}, {});
  if (fast.find("start=\"0s\" duration=\"60/30s\"") == std::string::npos ||
      fast.find("offset=\"0/60000s\" duration=\"119119/60000s\"") == std::string::npos) return 1;
  const auto tiny = make_fcpxml(session.format,
      {{"Short", "file:///short.mp4", 0, 16667, false, 1920, 1080, 60, 1}}, {});
  if (tiny.find("offset=\"0/30000s\" duration=\"1/60s\"") == std::string::npos) return 1;
  session.cuts = {{0, "Intro", ""}, {1001000, "Cut <\"1\"> & '2'\x01", "A&B, Wide"}};
  const auto xml = make_fcpxml(session.format, session.clips, session.cuts);
  for (const char *expected : {
           "frameDuration=\"1001/30000s\"", "frameDuration=\"1/60s\"",
           "start=\"0s\" duration=\"120/60s\"",
           "offset=\"0/30000s\" duration=\"59059/30000s\"",
           "lane=\"2\" start=\"0s\" offset=\"15015/30000s\"",
           "lane=\"2\" start=\"0s\" offset=\"45045/30000s\"",
           "sequence format=\"f0\" duration=\"60060/30000s\"",
           "marker start=\"30030/30000s\"", "A&amp;B, Wide",
           "Cut &lt;&quot;1&quot;&gt; &amp; &apos;2&apos;",
           "file:///D:/a%20&amp;%20b.mp4"}) {
    if (xml.find(expected) == std::string::npos) {
      std::cerr << "Missing " << expected << '\n';
      return 1;
    }
  }
  std::cout << xml;
  return 0;
}
