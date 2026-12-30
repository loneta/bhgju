#ifndef AHRAMIT_PLANNER_H
#define AHRAMIT_PLANNER_H

#ifdef __cplusplus
extern "C" {
#endif

char *ahramit_recommend(const char *input);
void ahramit_planner_free_string(char *value);

#ifdef __cplusplus
}
#endif

#endif
