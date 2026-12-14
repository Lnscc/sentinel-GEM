package com.example.globalnewsenginev1.stories.query;

/** An exact subset of the full map's positions and marker image metadata. */
public record StoryMapPreview(double latitude, double longitude, String imageUrl) { }
