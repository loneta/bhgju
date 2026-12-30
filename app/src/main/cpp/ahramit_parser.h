#ifndef AHRAMIT_PARSER_H
#define AHRAMIT_PARSER_H
#ifdef __cplusplus
extern "C" {
#endif
char *ahramit_parse_task(const char *input);
char *ahramit_parse_tasks(const char *input, int current_weekday);
void ahramit_free_string(char *value);
#ifdef __cplusplus
}
#endif
#endif
