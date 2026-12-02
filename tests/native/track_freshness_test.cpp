#include "TrackFreshness.h"
#include "VideoPlayoutClock.h"

#include <cassert>

static void verify_playback_freshness()
{
  using namespace std::chrono_literals;
  using Playback = cr::feed::RtmpPlaybackFreshness;
  const Playback::Clock::time_point start{};
  Playback audiovisual(true);
  auto progress = audiovisual.observe(0, 1, start);
  assert(!progress.primary_started);
  progress = audiovisual.observe(1, 10, start + 1s);
  assert(progress.primary_started && !progress.reconnect);
  progress = audiovisual.observe(1, 40, start + 3s);
  assert(progress.video_stalled && !progress.audio_stalled && !progress.reconnect);
  progress = audiovisual.observe(1, 90, start + 6s);
  assert(!progress.video_stalled && !progress.reconnect);
  assert(audiovisual.deadline() == start + 7s);
  progress = audiovisual.observe(1, 100, start + 7s);
  assert(progress.reconnect); // Continuing PCM must not keep frozen video connected.

  Playback recovered(true);
  recovered.observe(1, 1, start);
  progress = recovered.observe(1, 1, start + 2s);
  assert(progress.video_stalled && progress.audio_stalled);
  progress = recovered.observe(2, 1, start + 5s);
  assert(progress.primary_started && !progress.reconnect);
  progress = recovered.observe(2, 1, start + 6s);
  assert(!progress.reconnect);

  Playback audio_only(false);
  progress = audio_only.observe(0, 1, start);
  assert(progress.primary_started);
  progress = audio_only.observe(0, 1, start + 2s);
  assert(progress.audio_stalled && !progress.video_stalled && !progress.reconnect);
  progress = audio_only.observe(0, 1, start + 6s);
  assert(progress.reconnect);
}

static void verify_video_playout()
{
  using namespace std::chrono_literals;
  using Playout = cr::feed::VideoPlayoutClock;
  const Playout::Clock::time_point start{};
  Playout video;
  video.configure(30);
  auto first = video.schedule(0, start);
  assert(first && first->reset && first->time == start + 80ms);
  auto second = video.schedule(33000, start + 58ms);
  auto third = video.schedule(67000, start + 59ms);
  assert(second && !second->reset && second->time == start + 113ms);
  assert(third && !third->reset && third->time == start + 147ms);
  assert(!video.schedule(67000, start + 60ms));
  assert(!video.schedule(64000, start + 60ms));
  auto restart = video.schedule(0, start + 4s);
  assert(!restart); // a small out-of-order PTS cannot rewind displayed frames
  restart = video.schedule(100000, start + 4s);
  assert(restart && restart->reset && restart->time == start + 4080ms);
  restart = video.schedule(800000, start + 4100ms);
  assert(restart && restart->reset && restart->time == start + 4180ms);
  restart = video.schedule(0, start + 4200ms);
  assert(restart && restart->reset && restart->time == start + 4280ms);
  video.configure(60);
  first = video.schedule(0, start);
  assert(first && first->time == start + 40ms);
  video.reset();
  assert(video.schedule(30, start + 20ms)->reset);
  assert(!Playout::expired(start, start + 200ms));
  assert(Playout::expired(start, start + 201ms));
  assert(Playout::expired(start, start + 3s));
}

static void verify_playout_under_bursts()
{
  using namespace std::chrono_literals;
  using Playout = cr::feed::VideoPlayoutClock;
  const Playout::Clock::time_point start{};
  Playout video;
  video.configure(50);
  assert(video.schedule(0, start)->time == start + 48ms);
  assert(video.schedule(20'000, start + 1ms)->time == start + 68ms);
  assert(video.schedule(40'000, start + 2ms)->time == start + 88ms);
  const auto tail = video.schedule(60'000, start + 3ms);
  assert(tail && tail->time == start + 108ms && !tail->replace_tail);
  for (int frame = 4; frame <= 12; ++frame)
  {
    const auto burst = video.schedule(frame * 20'000, start + 4ms, true);
    assert(burst && burst->replace_tail && !burst->reset && burst->time == tail->time);
  }
  const auto resumed = video.schedule(260'000, start + 80ms);
  assert(resumed && !resumed->reset && !resumed->replace_tail && resumed->time == start + 128ms);
  const auto lead_overflow = video.schedule(320'000, start + 80ms);
  assert(lead_overflow && !lead_overflow->replace_tail && lead_overflow->time == start + 188ms);
  const auto capped = video.schedule(340'000, start + 80ms);
  assert(capped && capped->replace_tail && !capped->reset && capped->time == lead_overflow->time);
}

int main()
{
  using namespace std::chrono_literals;
  using Freshness = cr::feed::TrackFreshness;
  const Freshness::Clock::time_point start{};
  Freshness video, audio;
  assert(video.deadline(2s) == Freshness::Clock::time_point::max());
  assert(!audio.expired(0, start, 2s));
  assert(!audio.expired(0, start + 5s, 2s)); // no PCM has been published
  assert(!video.expired(1, start + 5s, 2s));
  assert(video.deadline(2s) == start + 7s);
  assert(!audio.expired(1, start + 5s, 2s));
  assert(!video.expired(61, start + 7s, 2s));
  assert(audio.expired(1, start + 7s, 2s)); // video must not keep audio ready
  assert(audio.deadline(2s) == Freshness::Clock::time_point::max());
  assert(!audio.expired(1, start + 10s, 2s)); // revoke once per stall
  assert(!audio.expired(2, start + 10s, 2s));
  assert(audio.expired(2, start + 12s, 2s));
  verify_playback_freshness();
  verify_video_playout();
  verify_playout_under_bursts();
}
