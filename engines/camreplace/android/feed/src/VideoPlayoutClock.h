#pragma once

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <optional>

namespace cr::feed
{

class VideoPlayoutClock
{
public:
  using Clock = std::chrono::steady_clock;
  using Milliseconds = std::chrono::milliseconds;
  using Microseconds = std::chrono::microseconds;

  struct Deadline
  {
    Clock::time_point time;
    bool reset;
  };

  void configure(int fps) noexcept
  {
    lead_ = Milliseconds(std::clamp(2400 / std::clamp(fps, 1, 120), 30, 100));
    reset();
  }

  void reset() noexcept { last_pts_ = -1; }

  static bool expired(Clock::time_point queued, Clock::time_point now) noexcept
  {
    return now - queued > Milliseconds(200);
  }

  std::optional<Deadline> schedule(int64_t pts, Clock::time_point now) noexcept
  {
    if (pts < 0)
      return std::nullopt;
    if (last_pts_ < 0)
      return anchor(pts, now);
    const int64_t change = pts - last_pts_;
    if (change < -250000 || change > 500000)
      return anchor(pts, now);
    if (change <= 0)
      return std::nullopt;

    const auto time = last_due_ + Microseconds(change);
    if (time > now + lead_ + Milliseconds(60) || time + Milliseconds(120) < now)
      return anchor(pts, now);
    last_pts_ = pts;
    last_due_ = time;
    return Deadline{time, false};
  }

private:
  Deadline anchor(int64_t pts, Clock::time_point now) noexcept
  {
    last_pts_ = pts;
    last_due_ = now + lead_;
    return {last_due_, true};
  }

  Milliseconds lead_{80};
  int64_t last_pts_ = -1;
  Clock::time_point last_due_{};
};

} // namespace cr::feed
