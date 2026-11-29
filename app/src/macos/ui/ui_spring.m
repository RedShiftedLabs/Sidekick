#import "ui_spring.h"
#include <math.h>

bool
sc_prefers_reduced_motion(void) {
    return [NSWorkspace sharedWorkspace].accessibilityDisplayShouldReduceMotion;
}

bool
sc_prefers_reduced_transparency(void) {
    return [NSWorkspace sharedWorkspace].accessibilityDisplayShouldReduceTransparency;
}

static void
spring_params_for_preset(ScSpringPreset preset,
                         CGFloat *mass,
                         CGFloat *stiffness,
                         CGFloat *damping) {
    switch (preset) {
        case ScSpringPresetMomentum:
            *mass = 1.0;
            *stiffness = 310.0;
            *damping = 28.8;
            break;
        case ScSpringPresetMicroPress:
            *mass = 1.0;
            *stiffness = 2014.0;
            *damping = 89.76;
            break;
        case ScSpringPresetDefault:
        default:
            *mass = 1.0;
            *stiffness = 385.5;
            *damping = 39.27;
            break;
    }
}

void
sc_spring_animate_layer(CALayer *layer,
                        NSString *keyPath,
                        id toValue,
                        ScSpringPreset preset,
                        void (^ _Nullable completion)(BOOL finished)) {
    if (!layer || !keyPath || !toValue) {
        if (completion) {
            completion(NO);
        }
        return;
    }

    CALayer *presentation = layer.presentationLayer;
    id fromValue = [(presentation ?: layer) valueForKeyPath:keyPath];

    NSString *animKey = [NSString stringWithFormat:@"sc.spring.%@", keyPath];
    [layer removeAnimationForKey:animKey];

    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    [layer setValue:toValue forKeyPath:keyPath];
    [CATransaction commit];

    if (sc_prefers_reduced_motion()) {
        CABasicAnimation *fade = [CABasicAnimation animationWithKeyPath:keyPath];
        fade.fromValue = fromValue ?: toValue;
        fade.toValue = toValue;
        fade.duration = 0.14;
        fade.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
        [CATransaction begin];
        if (completion) {
            [CATransaction setCompletionBlock:^{
                completion(YES);
            }];
        }
        [layer addAnimation:fade forKey:animKey];
        [CATransaction commit];
        return;
    }

    CGFloat mass = 1.0;
    CGFloat stiffness = 385.5;
    CGFloat damping = 39.27;
    spring_params_for_preset(preset, &mass, &stiffness, &damping);

    CASpringAnimation *spring = [CASpringAnimation animationWithKeyPath:keyPath];
    spring.mass = mass;
    spring.stiffness = stiffness;
    spring.damping = damping;
    spring.initialVelocity = 0.0;
    spring.fromValue = fromValue ?: toValue;
    spring.toValue = toValue;
    spring.duration = spring.settlingDuration;

    [CATransaction begin];
    if (completion) {
        [CATransaction setCompletionBlock:^{
            completion(YES);
        }];
    }
    [layer addAnimation:spring forKey:animKey];
    [CATransaction commit];
}

NSPoint
sc_project_point(NSPoint origin, CGPoint velocityPtPerSec, CGFloat decelerationRate) {
    CGFloat rate = (decelerationRate > 0.0 && decelerationRate < 1.0) ? decelerationRate : 0.998;
    // Standard deceleration projection: (v / 1000) * (rate / (1 - rate))
    CGFloat factor = (rate / (1.0 - rate)) / 1000.0;
    return NSMakePoint(origin.x + velocityPtPerSec.x * factor,
                       origin.y + velocityPtPerSec.y * factor);
}

CGFloat
sc_rubberband_offset(CGFloat offset, CGFloat dimension, CGFloat coefficient) {
    if (dimension <= 0.0) {
        return 0.0;
    }
    CGFloat c = (coefficient > 0.0) ? coefficient : 0.55;
    CGFloat absOffset = fabs(offset);
    CGFloat result = (1.0 - (1.0 / ((absOffset * c / dimension) + 1.0))) * dimension;
    return (offset < 0.0) ? -result : result;
}
