#ifndef AHRAMIT_TOKENIZER_H
#define AHRAMIT_TOKENIZER_H

void *ahramit_tokenizer_load(const char *path);
char *ahramit_tokenizer_encode_json(void *handle, const char *text);
void ahramit_tokenizer_free(void *handle);

#endif
