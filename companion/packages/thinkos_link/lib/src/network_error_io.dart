import 'dart:io';

bool connectivityError(Object error) =>
    error is SocketException || error is HttpException;
