#pragma once

#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#include <stdbool.h>

typedef NS_ENUM(NSInteger, ScSpringPreset) {
    ScSpringPresetDefault = 0,   // mass=1, stiffness=385.5, damping=39.27
    ScSpringPresetMomentum = 1,  // mass=1, stiffness=310.0, damping=28.8
    ScSpringPresetMicroPress = 2 // mass=1, stiffness=2014.0, damping=89.76
};

#ifdef __cplusplus
extern "C" {
#endif

bool
sc_prefers_reduced_motion(void);

bool
sc_prefers_reduced_transparency(void);

void
sc_spring_animate_layer(CALayer *layer,
                        NSString *keyPath,
                        id toValue,
                        ScSpringPreset preset,
                        void (^ _Nullable completion)(BOOL finished));

NSPoint
sc_project_point(NSPoint origin, CGPoint velocityPtPerSec, CGFloat decelerationRate);

CGFloat
sc_rubberband_offset(CGFloat offset, CGFloat dimension, CGFloat coefficient);

#ifdef __cplusplus
}
#endif
