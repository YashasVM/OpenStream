#include "iso-timeline.hpp"

#include <iostream>

using namespace openstream::iso;

int main() {
  IsoTimeline session;
  session.format = {1920, 1080, 30000, 1001};
  if (session.elapsed(session.origin + std::chrono::milliseconds(500)) != 500000 ||
      session.format.frames(1001000000) != 30000 ||
      !make_fcpxml(session.format, {}, {}).empty()) return 1;
  session.append({"Wide", "file:///D:/wide%202.mp4", 1501500, 500500});
  session.append({"A&B", "file:///D:/a%20&%20b.mp4", 0, 2002000, true, 1280, 720, 60, 1});
  session.append({"Wide", "file:///D:/wide.mp4", 500500, 1001000});
  session.cuts = {{0, "Intro", ""}, {1001000, "Cut <\"1\"> & '2'\x01", "A&B, Wide"}};
  const auto xml = make_fcpxml(session.format, session.clips, session.cuts);
  for (const char *expected : {
           "frameDuration=\"1001/30000s\"", "frameDuration=\"1/60s\"",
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
