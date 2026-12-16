#include "fisheye_lut.h"
#include "parallel_batch.h"

namespace evcam {

std::shared_ptr<const LensPlan> prepareLenses(const Scene& scene, const std::shared_ptr<const LensPlan>& previous,
                                              bool useLut) {
    LensTable profiles{};
    for (int i = 0; i < kCameraCount; ++i) {
        profiles[i] = LensUniforms::from(scene.main[i]);
        profiles[kCameraCount + i] = LensUniforms::from(scene.blindSpot[i]);
    }
    if (previous && previous->profiles == profiles) return previous;
    auto plan = std::make_shared<LensPlan>();
    plan->profiles = profiles;
    if (!useLut) return plan;

    // Identical presets often cover several cameras and both displays. Keep
    // existing layers immutable: an encoder draw may still use the old plan.
    std::array<int, kActiveLensSlots> jobs{}, source{};
    size_t count = 0;
    for (int i = 0; i < kActiveLensSlots; ++i) {
        source[i] = i;
        if (profiles[i].inverseZoom <= 0.f) continue;
        if (previous) {
            for (int j = 0; j < kActiveLensSlots; ++j) {
                if (profiles[i] == previous->profiles[j]) {
                    plan->layers[i] = previous->layers[j];
                    break;
                }
            }
            if (plan->layers[i]) continue;
        }
        for (size_t j = 0; j < count; ++j) {
            if (profiles[i] == profiles[jobs[j]]) {
                source[i] = jobs[j];
                break;
            }
        }
        if (source[i] == i) jobs[count++] = i;
    }
    parallelBatch(count, [&](size_t job) {
        const int slot = jobs[job];
        auto layer = std::make_shared_for_overwrite<FisheyeLutLayer>();
        buildFisheyeLutLayer(profiles[slot], *layer);
        plan->layers[slot] = std::move(layer);
    });
    for (int i = 0; i < kActiveLensSlots; ++i) {
        if (source[i] != i) plan->layers[i] = plan->layers[source[i]];
    }
    return plan;
}

}  // namespace evcam
